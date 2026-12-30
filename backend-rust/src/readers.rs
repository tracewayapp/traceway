//! The threads that read uploads. That is work for the CPU alone, so there are no more of them than
//! CPUs: each upload is read from beginning to end with its memory at hand, where hundreds of threads
//! would take turns and find it gone from the caches each time.

use std::{
    any::Any,
    cell::Cell,
    collections::VecDeque,
    panic::{AssertUnwindSafe, catch_unwind, resume_unwind},
    sync::Mutex,
    thread::available_parallelism,
    time::Duration,
};

use tokio::{sync::oneshot, task::spawn_blocking, time::timeout};

use crate::{
    error::{Result, err},
    unwind::Lock,
};

/// After so long without an answer one of the readers may be stuck, and another helps out.
const PATIENCE: Duration = Duration::from_millis(if cfg!(test) { 20 } else { 1000 });

type Job = Box<dyn FnOnce() + Send>;

static READERS: Mutex<Readers> = Mutex::new(Readers {
    waiting: VecDeque::new(),
    reading: 0,
    replaced: 0,
    stuck: 0,
    taken: 0,
});

struct Readers {
    waiting: VecDeque<Job>,
    /// How many threads read.
    reading: usize,
    /// How many of those that may be stuck do not count any more.
    replaced: usize,
    /// They have a job that was taken no later than this one.
    stuck: u64,
    /// How many jobs were taken so far.
    taken: u64,
}

thread_local! {
    /// Which job this thread took, if it is one of the readers.
    static READS: Cell<Option<u64>> = const { Cell::new(None) };
}

/// Runs `work` as soon as a CPU is free for it. If it has to wait for something, it calls [`leave`].
pub async fn read<T: Send + 'static>(work: impl FnOnce() -> T + Send + 'static) -> Result<T> {
    let (done, mut result) = oneshot::channel::<Result<T, Box<dyn Any + Send>>>();
    submit(Box::new(move || {
        let _ = done.send(catch_unwind(AssertUnwindSafe(work)));
    }));
    let result = loop {
        let taken = READERS.guard().taken;
        match timeout(PATIENCE, &mut result).await {
            Ok(result) => break result,
            Err(_) => replace(taken),
        }
    };
    match result {
        Ok(Ok(value)) => Ok(value),
        Ok(Err(panic)) => resume_unwind(panic),
        Err(_) => Err(err(503, "server shutting down, retry later").retry_after(2)),
    }
}

/// This thread is about to wait for something else than the CPU, so another may read meanwhile.
pub fn leave() {
    if let Some(number) = READS.take()
        && let Some((job, number)) = next(number)
    {
        start(job, number);
    }
}

fn submit(job: Job) {
    let mut readers = READERS.guard();
    if readers.reading >= available() {
        readers.waiting.push_back(job);
        return;
    }
    readers.reading += 1;
    readers.taken += 1;
    let number = readers.taken;
    drop(readers);
    start(job, number);
}

fn start(mut job: Job, mut number: u64) {
    drop(spawn_blocking(move || {
        loop {
            READS.set(Some(number));
            job();
            let Some(done) = READS.take() else { return };
            match next(done) {
                Some(other) => (job, number) = other,
                None => return,
            }
        }
    }));
}

/// What the thread that has read `done` reads next, if it is to go on.
fn next(done: u64) -> Option<(Job, u64)> {
    let mut readers = READERS.guard();
    if readers.replaced > 0 && done <= readers.stuck {
        readers.replaced -= 1;
        return None;
    }
    let job = readers.waiting.pop_front();
    match job {
        Some(_) => readers.taken += 1,
        None => readers.reading -= 1,
    }
    job.map(|job| (job, readers.taken))
}

/// Starts another reader if none has taken a job since `taken`.
fn replace(taken: u64) {
    let mut readers = READERS.guard();
    if readers.taken == taken
        && let Some(job) = readers.waiting.pop_front()
    {
        readers.taken += 1;
        readers.replaced += 1;
        readers.stuck = taken;
        drop(readers);
        start(job, taken + 1);
    }
}

fn available() -> usize {
    static CPUS: std::sync::LazyLock<usize> =
        std::sync::LazyLock::new(|| available_parallelism().map_or(1, usize::from));
    *CPUS
}

#[cfg(test)]
mod tests {
    use std::{
        sync::{
            Arc,
            atomic::{AtomicUsize, Ordering},
        },
        thread::sleep,
    };

    use futures_util::future::join_all;

    use super::*;

    /// The tests share the readers.
    static TURN: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

    #[tokio::test]
    async fn no_more_read_than_there_are_cpus() {
        let _turn = TURN.lock().await;
        let now = Arc::new(AtomicUsize::new(0));
        let jobs = (0..available() * 4).map(|_| {
            let now = now.clone();
            read(move || {
                let reading = now.fetch_add(1, Ordering::SeqCst) + 1;
                sleep(Duration::from_millis(5));
                now.fetch_sub(1, Ordering::SeqCst);
                reading
            })
        });
        let seen = join_all(jobs).await;
        assert!(seen.into_iter().all(|n| n.unwrap() <= available()));
    }

    #[tokio::test]
    async fn whoever_waits_leaves_the_cpu_to_others() {
        let _turn = TURN.lock().await;
        let (send, receive) = std::sync::mpsc::channel();
        let receive = Arc::new(Mutex::new(receive));
        let waiting = (0..available()).map(|_| {
            let receive = receive.clone();
            read(move || {
                leave();
                receive.guard().recv().unwrap()
            })
        });
        let sending = async {
            for number in 0..available() {
                let send = send.clone();
                read(move || send.send(number).unwrap()).await.unwrap();
            }
        };
        let (got, ()) = tokio::join!(join_all(waiting), sending);
        assert_eq!(got.len(), available());
    }

    #[tokio::test]
    async fn one_that_is_stuck_is_replaced() {
        let _turn = TURN.lock().await;
        let (send, receive) = std::sync::mpsc::channel();
        let receive = Arc::new(Mutex::new(receive));
        let stuck = (0..available()).map(|_| {
            let receive = receive.clone();
            read(move || receive.guard().recv().unwrap())
        });
        let release = async {
            for _ in 0..available() {
                let send = send.clone();
                read(move || send.send(()).unwrap()).await.unwrap();
            }
        };
        let (stuck, ()) = tokio::join!(join_all(stuck), release);
        assert!(stuck.into_iter().all(|result| result.is_ok()));
    }

    #[tokio::test]
    async fn a_replacement_goes_on_reading() {
        let _turn = TURN.lock().await;
        let (send, receive) = std::sync::mpsc::channel();
        let receive = Arc::new(Mutex::new(receive));
        let stuck: Vec<_> = (0..available())
            .map(|_| {
                let receive = receive.clone();
                tokio::spawn(read(move || receive.guard().recv().unwrap()))
            })
            .collect();
        tokio::task::yield_now().await;
        let started = std::time::Instant::now();
        let others = join_all((0..200).map(|_| read(|| ()))).await;
        assert!(others.into_iter().all(|result| result.is_ok()));
        assert!(started.elapsed() < PATIENCE * 50);
        for _ in &stuck {
            send.send(()).unwrap();
        }
        assert!(join_all(stuck).await.into_iter().all(|done| done.is_ok()));
        // Whoever was stuck has left, so there are as many readers as before.
        let readers = READERS.guard();
        assert_eq!((readers.reading, readers.replaced), (0, 0));
    }

    #[tokio::test]
    async fn a_panic_goes_on_in_the_caller() {
        let _turn = TURN.lock().await;
        let panicking = tokio::spawn(read(|| panic!("no")));
        assert!(panicking.await.unwrap_err().is_panic());
        assert_eq!(read(|| 1).await.unwrap(), 1);
    }
}
