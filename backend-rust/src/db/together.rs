//! Writes that wait for each other go into the store as one, which has more work with every commit than
//! with the rows in it.

use std::{
    cell::RefCell,
    collections::VecDeque,
    marker::PhantomData,
    mem, slice,
    sync::{
        Arc, Condvar, Mutex, PoisonError,
        atomic::{AtomicU64, Ordering},
    },
    time::{Duration, Instant},
};

use crate::unwind::Lock;

/// Large uploads are written alone, so that nobody waits long for the rows of others.
const MAX_ROWS: usize = 20_000;

/// Whoever waited so long no longer relies on the group before it: a store that does not answer may take
/// minutes to be given up.
const LATE: Duration = Duration::from_secs(2);

/// How long a group waits for uploads that are being read.
struct Patience {
    /// It is this part of the time that the group before it took to store.
    share: u32,
    longest: Duration,
    /// Whether the first of a group also waits when nothing is being stored.
    when_idle: bool,
}

/// The CPU that stores the groups also reads the uploads, so waiting takes nothing from it.
#[cfg(not(feature = "pgch"))]
const PATIENCE: Patience = Patience {
    share: 1,
    longest: Duration::from_millis(10),
    when_idle: true,
};
/// The server that stores them has nothing to do meanwhile.
#[cfg(feature = "pgch")]
const PATIENCE: Patience = Patience {
    share: 4,
    longest: Duration::from_millis(5),
    when_idle: false,
};

static UPCOMING: Mutex<usize> = Mutex::new(0);
static ALL_HERE: Condvar = Condvar::new();

thread_local! {
    static READING: RefCell<Option<Upcoming>> = const { RefCell::new(None) };
}

/// An upload that was received and will have rows to store in a moment.
pub struct Upcoming(());

impl Upcoming {
    pub fn announce() -> Self {
        *UPCOMING.guard() += 1;
        Self(())
    }

    /// From now on it is this thread that reads it.
    pub fn read_here(self) -> Reading {
        READING.set(Some(self));
        Reading(PhantomData)
    }
}

impl Drop for Upcoming {
    fn drop(&mut self) {
        let mut upcoming = UPCOMING.guard();
        *upcoming -= 1;
        if *upcoming == 0 {
            ALL_HERE.notify_all();
        }
    }
}

/// Until it is dropped, the thread may read an upload that others wait for.
pub struct Reading(PhantomData<*const ()>);

impl Drop for Reading {
    fn drop(&mut self) {
        arrived();
    }
}

/// Nobody has to wait any longer for the upload that this thread reads.
pub fn arrived() {
    drop(READING.take());
}

fn wait_for_upcoming(patience: Duration) {
    let upcoming = UPCOMING.guard();
    if *upcoming > 0 && !patience.is_zero() {
        drop(ALL_HERE.wait_timeout_while(upcoming, patience, |upcoming| *upcoming > 0));
    }
}

/// What fails for several at once.
pub trait Failure {
    /// The same failure for another of them.
    fn again(&self) -> Self;
    /// Whether surely nothing was stored, for what was in the writes.
    fn is_refusal(&self) -> bool;
    /// What becomes of the others when storing them panics.
    fn panicked() -> Self;
}

impl Failure for crate::Error {
    fn again(&self) -> Self {
        self.clone()
    }

    fn is_refusal(&self) -> bool {
        !self.is_transient()
    }

    fn panicked() -> Self {
        crate::error::internal("storing the rows of several uploads panicked")
    }
}

/// Where writes wait while others are stored. The first in line then takes along those behind it, and
/// waits a little for those that are still being read. One on its own starts at once.
pub struct Together<W, E> {
    /// How many groups are stored at the same time.
    turns: usize,
    line: Mutex<Line<W, E>>,
    patience: Patience,
    late: Duration,
    /// How long the last group took, in nanoseconds.
    last: AtomicU64,
}

struct Line<W, E> {
    waiting: VecDeque<Waiting<W, E>>,
    storing: usize,
}

struct Waiting<W, E> {
    write: W,
    rows: usize,
    call: Arc<Call<W, E>>,
}

/// How whoever waits hears of its write.
struct Call<W, E> {
    news: Mutex<Option<News<W, E>>>,
    arrived: Condvar,
}

enum News<W, E> {
    /// It is the first in line and gets its write back, to store it with those behind it.
    Turn(W),
    Done(Result<(), E>),
}

impl<W, E> Call<W, E> {
    fn tell(&self, news: News<W, E>) {
        *self.news.guard() = Some(news);
        self.arrived.notify_one();
    }

    fn wait(&self) -> News<W, E> {
        loop {
            if let Some(news) = self.wait_for(Duration::MAX) {
                return news;
            }
        }
    }

    fn wait_for(&self, time: Duration) -> Option<News<W, E>> {
        let waited = self
            .arrived
            .wait_timeout_while(self.news.guard(), time, |news| news.is_none());
        let (mut news, _) = waited.unwrap_or_else(PoisonError::into_inner);
        news.take()
    }
}

/// Held by whoever stores a group. Also after a panic the others in it are answered, and the next in
/// line gets the turn.
struct Turn<'a, W, E: Failure> {
    of: &'a Together<W, E>,
    others: VecDeque<Arc<Call<W, E>>>,
}

impl<W, E: Failure> Drop for Turn<'_, W, E> {
    fn drop(&mut self) {
        for call in self.others.drain(..) {
            call.tell(News::Done(Err(E::panicked())));
        }
        let mut line = self.of.line.guard();
        match line.waiting.pop_front() {
            Some(first) => {
                drop(line);
                first.call.tell(News::Turn(first.write));
            }
            None => line.storing -= 1,
        }
    }
}

impl<W, E: Failure> Together<W, E> {
    pub fn new(turns: usize) -> Self {
        Self {
            turns: turns.max(1),
            line: Mutex::new(Line {
                waiting: VecDeque::new(),
                storing: 0,
            }),
            patience: PATIENCE,
            late: LATE,
            last: AtomicU64::new(0),
        }
    }

    /// Returns once `write`, which has so many rows, is stored. `store` gets it with those of others, and
    /// stores all of them or none. If it refuses a group for what is in it, each is stored on its own, so
    /// that none fails for the rows of another.
    pub fn add(
        &self,
        write: W,
        rows: usize,
        store: impl Fn(&[W]) -> Result<(), E>,
    ) -> Result<(), E> {
        let (write, waited) = match self.line_up(write, rows) {
            Ok(turn) => turn,
            Err(done) => return done,
        };
        let mut turn = Turn {
            of: self,
            others: VecDeque::new(),
        };
        let mut writes = vec![write];
        if (waited || self.patience.when_idle) && self.has_room(rows) {
            let last = Duration::from_nanos(self.last.load(Ordering::Relaxed));
            let patience = last / self.patience.share;
            wait_for_upcoming(patience.min(self.patience.longest));
        }
        self.take_others(rows, &mut writes, &mut turn.others);
        let begun = Instant::now();
        let stored = store(&writes);
        let took = begun.elapsed().as_nanos() as u64;
        self.last.store(took, Ordering::Relaxed);
        if !turn.others.is_empty() && stored.as_ref().is_err_and(E::is_refusal) {
            let own = store(&writes[..1]);
            for write in &writes[1..] {
                let result = store(slice::from_ref(write));
                if let Some(call) = turn.others.pop_front() {
                    call.tell(News::Done(result));
                }
            }
            return own;
        }
        // The next group first: the store is idle.
        let others = mem::take(&mut turn.others);
        drop(turn);
        for call in others {
            let result = stored.as_ref().copied().map_err(E::again);
            call.tell(News::Done(result));
        }
        stored
    }

    /// The write again when it is its turn, and whether it had to wait for that. Else what became of it.
    fn line_up(&self, write: W, rows: usize) -> Result<(W, bool), Result<(), E>> {
        let mut line = self.line.guard();
        if line.storing < self.turns {
            line.storing += 1;
            drop(line);
            arrived();
            return Ok((write, false));
        }
        let call = Arc::new(Call {
            news: Mutex::new(None),
            arrived: Condvar::new(),
        });
        line.waiting.push_back(Waiting {
            write,
            rows,
            call: call.clone(),
        });
        drop(line);
        // Not before it is in line: the group that waits for it would leave without it.
        arrived();
        let news = call.wait_for(self.late);
        let news = news.or_else(|| self.step_out(&call).map(News::Turn));
        match news.unwrap_or_else(|| call.wait()) {
            News::Turn(write) => Ok((write, true)),
            News::Done(result) => Err(result),
        }
    }

    /// Takes a write out of the line, to store it next to the group that takes so long. None if that has
    /// just been taken by another.
    fn step_out(&self, call: &Arc<Call<W, E>>) -> Option<W> {
        let mut line = self.line.guard();
        let is_it = |waiting: &Waiting<W, E>| Arc::ptr_eq(&waiting.call, call);
        let at = line.waiting.iter().position(is_it)?;
        let waiting = line.waiting.remove(at)?;
        line.storing += 1;
        Some(waiting.write)
    }

    /// Whether a group with those in line could take more.
    fn has_room(&self, own: usize) -> bool {
        let line = self.line.guard();
        let waiting: usize = line.waiting.iter().map(|waiting| waiting.rows).sum();
        own + waiting < MAX_ROWS
    }

    fn take_others(&self, own: usize, writes: &mut Vec<W>, calls: &mut VecDeque<Arc<Call<W, E>>>) {
        let mut line = self.line.guard();
        let mut rows = own;
        let mut fits = |waiting: &mut Waiting<W, E>| {
            rows += waiting.rows;
            rows <= MAX_ROWS
        };
        while let Some(waiting) = line.waiting.pop_front_if(&mut fits) {
            writes.push(waiting.write);
            calls.push_back(waiting.call);
        }
    }
}

#[cfg(test)]
mod tests {
    use std::{sync::atomic::AtomicUsize, thread};

    use super::*;
    use crate::error::{Error, err};

    /// Adds the writes 0 to `count` while the first is held up, and returns the groups they went in.
    fn groups(
        count: usize,
        rows: usize,
        store: impl Fn(&[usize]) -> Result<(), Error> + Sync,
    ) -> (Vec<Vec<usize>>, Vec<Result<(), Error>>) {
        let together = Together {
            late: Duration::MAX,
            ..Together::new(1)
        };
        let seen = Mutex::new(vec![]);
        let add = |write| {
            together.add(write, rows, |writes| {
                if writes == [0] {
                    let all = |line: &Line<_, _>| line.waiting.len() == count - 1;
                    while !all(&together.line.guard()) {
                        thread::sleep(Duration::from_millis(1));
                    }
                }
                seen.guard().push(writes.to_vec());
                store(writes)
            })
        };
        let results = thread::scope(|scope| {
            let writers: Vec<_> = (0..count)
                .map(|write| {
                    let writer = scope.spawn(move || add(write));
                    while write == 0 && together.line.guard().storing == 0 {
                        thread::sleep(Duration::from_millis(1));
                    }
                    writer
                })
                .collect();
            let failed = |_| Err(err(500, "panicked"));
            let writers = writers.into_iter();
            writers.map(|w| w.join().unwrap_or_else(failed)).collect()
        });
        let line = together.line.guard();
        assert_eq!((line.storing, line.waiting.len()), (0, 0));
        let mut seen = mem::take(&mut *seen.guard());
        seen.iter_mut().for_each(|group| group.sort_unstable());
        (seen, results)
    }

    #[test]
    fn what_waits_is_stored_together() {
        let (groups, results) = groups(5, 100, |_| Ok(()));
        assert_eq!(groups, [vec![0], vec![1, 2, 3, 4]]);
        assert!(results.iter().all(Result::is_ok));
    }

    #[test]
    fn a_group_waits_for_what_is_being_read() {
        let together = Together {
            patience: Patience {
                share: 1,
                longest: Duration::from_secs(5),
                when_idle: true,
            },
            last: AtomicU64::new(u64::MAX),
            ..Together::new(1)
        };
        let groups = Mutex::new(vec![]);
        let add = |write: usize| {
            together.add(write, 1, |writes| {
                groups.guard().push(writes.len());
                Ok::<_, Error>(())
            })
        };
        let upcoming = Upcoming::announce();
        thread::scope(|scope| {
            scope.spawn(|| add(1));
            scope.spawn(|| {
                let _reading = upcoming.read_here();
                while together.line.guard().storing == 0 {
                    thread::sleep(Duration::from_millis(1));
                }
                add(2)
            });
        });
        assert_eq!(*groups.guard(), [2]);
        let _never = Upcoming::announce();
        together.last.store(0, Ordering::Relaxed);
        add(3).unwrap();
        assert_eq!(*groups.guard(), [2, 1]);
    }

    #[test]
    fn a_group_that_hangs_holds_up_nobody() {
        let together = Together {
            late: Duration::from_millis(20),
            ..Together::new(1)
        };
        let is_done = Mutex::new(false);
        let done = Condvar::new();
        thread::scope(|scope| {
            scope.spawn(|| {
                let hang = |_: &[usize]| {
                    let waited = done.wait_while(is_done.guard(), |done| !*done);
                    drop(waited);
                    Ok::<_, Error>(())
                };
                together.add(0, 1, hang)
            });
            while together.line.guard().storing == 0 {
                thread::sleep(Duration::from_millis(1));
            }
            together.add(1, 1, |_| Ok(())).unwrap();
            assert_eq!(together.line.guard().storing, 1);
            *is_done.guard() = true;
            done.notify_all();
        });
        assert_eq!(together.line.guard().storing, 0);
    }

    #[test]
    fn a_group_stays_small_enough() {
        let (groups, _) = groups(6, MAX_ROWS / 2, |_| Ok(()));
        let sizes: Vec<_> = groups.iter().map(Vec::len).collect();
        assert_eq!(sizes, [1, 2, 2, 1]);
        let (groups, _) = super::tests::groups(3, MAX_ROWS + 1, |_| Ok(()));
        assert_eq!(groups.len(), 3);
    }

    #[test]
    fn nobody_fails_for_the_rows_of_another() {
        let (groups, results) = groups(4, 1, |writes| match writes.contains(&2) {
            true => Err(err(500, "refused")),
            false => Ok(()),
        });
        assert_eq!(groups.len(), 2 + 3);
        let failed: Vec<_> = results.iter().map(Result::is_err).collect();
        assert_eq!(failed, [false, false, true, false]);
    }

    #[test]
    fn a_store_that_does_not_answer_is_not_asked_again() {
        let (groups, results) = groups(4, 1, |writes| match writes.len() {
            1 => Ok(()),
            _ => Err(err(503, "down").retry_after(2)),
        });
        assert_eq!(groups.len(), 2);
        let statuses = results.iter().skip(1).map(|r| r.as_ref().unwrap_err());
        assert!(statuses.map(Error::status).all(|status| status == 503));
    }

    #[test]
    fn a_panic_leaves_nobody_waiting() {
        let panics = AtomicUsize::new(0);
        let (_, results) = groups(4, 1, |writes| {
            if writes.len() > 1 {
                panics.fetch_add(1, Ordering::Relaxed);
                panic!("cannot store that");
            }
            Ok(())
        });
        assert_eq!(panics.into_inner(), 1);
        assert_eq!(results.iter().filter(|r| r.is_err()).count(), 3);
        let (_, results) = groups(4, 1, |writes| match writes {
            [0 | 1 | 3] => Ok(()),
            [_] => panic!("cannot store that"),
            _ => Err(err(500, "refused")),
        });
        assert!(results[2].is_err());
    }
}
