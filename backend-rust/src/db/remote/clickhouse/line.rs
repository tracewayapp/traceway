//! Where the inserts of several uploads for one table become one: ClickHouse makes a part of the table
//! out of every insert, whatever its size. Whoever waits for that has no thread, so that a few of them
//! do all the work, whose memory they have at hand.

use std::{
    cell::Cell,
    collections::VecDeque,
    mem, slice,
    sync::{Arc, Mutex},
    task::{Context, Poll, Wake, Waker},
    thread::{self, Thread},
    time::Duration,
};

use rusqlite::Result;
use tokio::{
    runtime::Handle,
    sync::oneshot::{self, Receiver, Sender},
    time::timeout,
};

use super::{Server, Store, insert::Closed};
use crate::{
    db::remote::{Failure, failure},
    monitoring, readers,
    unwind::Lock,
};

/// Large inserts are sent alone, so that nobody waits long for the rows of others.
const MAX_ROWS: usize = 20_000;
/// How many groups are sent at the same time, each of which the server stores with one thread.
const MAX_TURNS: usize = 3;
/// So many rows have to wait before another group is sent beside those under way. With fewer the server
/// would only have more parts to merge.
const ROWS_FOR_NEXT: usize = 5000;
/// Whoever waited so long no longer relies on the group before it: a server that does not answer may
/// take minutes to be given up.
const LATE: Duration = Duration::from_secs(2);

/// The inserts with one statement. The first is sent at once, and those that come meanwhile together
/// when it is stored, or when they are many.
#[derive(Default)]
pub struct Line(Mutex<State>);

#[derive(Default)]
struct State {
    waiting: VecDeque<Waiting>,
    /// How many rows those have.
    rows: usize,
    /// How many threads send what is in line.
    turns: usize,
    /// How often they were late. Those that were do not count any more.
    late: u64,
    /// The number of the insert that came last.
    count: u64,
}

impl State {
    /// Whether what waits is for a thread beside others that send something.
    fn is_enough_beside(&self, others: usize) -> bool {
        match others {
            0 => !self.waiting.is_empty(),
            _ => others < MAX_TURNS && self.rows >= ROWS_FOR_NEXT,
        }
    }
}

struct Waiting {
    number: u64,
    insert: Closed,
    done: Sender<Result<()>>,
}

/// An insert that is on its way.
pub struct Sending {
    done: Receiver<Result<()>>,
    /// Where it is in line, unless it is sent alone.
    place: Option<(Arc<Line>, Server, u64)>,
    /// What sends it alone, until a thread does.
    job: Job,
}

type Job = Arc<Mutex<Option<Box<dyn FnOnce() -> Result<()> + Send>>>>;

impl Sending {
    /// An insert that `send` sends on a thread of its own.
    pub fn alone(send: impl FnOnce() -> Result<()> + Send + 'static) -> Self {
        let (done, result) = oneshot::channel();
        let job: Job = Arc::new(Mutex::new(Some(Box::new(send))));
        let same = job.clone();
        drop(monitoring::blocking(move || {
            let send = same.guard().take();
            send.map(|send| done.send(send()))
        }));
        Self {
            done: result,
            place: None,
            job,
        }
    }

    /// Returns once it is stored.
    pub async fn stored(mut self) -> Result<()> {
        if let Some((line, server, number)) = self.place.take() {
            if let Ok(result) = timeout(LATE, &mut self.done).await {
                return result.unwrap_or_else(|_| Err(panicked()));
            }
            let mut state = line.0.guard();
            if state.waiting.iter().any(|w| w.number == number) {
                state.late += 1;
                state.turns = 1;
                let turn = Turn::new(&line, server, &state);
                drop(state);
                turn.hand_over();
            }
        }
        self.done.await.unwrap_or_else(|_| Err(panicked()))
    }

    /// The same for a thread that may wait.
    pub fn wait(self) -> Result<()> {
        struct Waiter(Thread);
        impl Wake for Waiter {
            fn wake(self: Arc<Self>) {
                self.0.unpark();
            }
        }
        readers::leave();
        // There may be no other thread to spare, and this one has nothing else to do.
        let send = self.job.guard().take();
        if let Some(send) = send {
            return send();
        }
        let waker = Waker::from(Arc::new(Waiter(thread::current())));
        let mut stored = Box::pin(self.stored());
        loop {
            match stored.as_mut().poll(&mut Context::from_waker(&waker)) {
                Poll::Ready(result) => return result,
                Poll::Pending => thread::park(),
            }
        }
    }
}

impl Line {
    /// Sends an insert, by this thread if nothing else is sent. It returns when that is stored.
    pub fn send(self: &Arc<Self>, insert: Closed, store: &Store) -> Result<()> {
        if Handle::try_current().is_err() {
            return store.send(slice::from_ref(&insert));
        }
        match self.enter(insert, &store.server) {
            Ok(sending) => sending.wait(),
            Err((insert, turn)) => {
                turn.has_begun();
                store.send(slice::from_ref(&insert))
            }
        }
    }

    /// Has an insert sent, by another thread if nothing else is.
    pub fn send_later(self: &Arc<Self>, insert: Closed, store: &Store) -> Sending {
        let (insert, turn) = match self.enter(insert, &store.server) {
            Ok(sending) => return sending,
            Err(first) => first,
        };
        let store = store.writer();
        Sending::alone(move || {
            turn.has_begun();
            store.send(slice::from_ref(&insert))
        })
    }

    /// Adds an insert to the line, unless nothing is being sent: then it has the turn.
    fn enter(
        self: &Arc<Self>,
        insert: Closed,
        server: &Server,
    ) -> Result<Sending, (Box<Closed>, Turn)> {
        let mut state = self.0.guard();
        if state.turns == 0 {
            state.turns = 1;
            return Err((insert.into(), Turn::new(self, server.clone(), &state)));
        }
        state.count += 1;
        state.rows += insert.count;
        let number = state.count;
        let (done, result) = oneshot::channel();
        state.waiting.push_back(Waiting {
            number,
            insert,
            done,
        });
        let next = state.is_enough_beside(state.turns).then(|| {
            state.turns += 1;
            Turn::new(self, server.clone(), &state)
        });
        drop(state);
        if let Some(turn) = next {
            turn.hand_over();
        }
        Ok(Sending {
            done: result,
            place: Some((self.clone(), server.clone(), number)),
            job: Job::default(),
        })
    }

    /// The next group for a turn, or nothing when others see to what waits.
    fn next(&self, turn: &Turn) -> Vec<Waiting> {
        let mut state = self.0.guard();
        if !turn.goes_on(&state) {
            return vec![];
        }
        let mut rows = 0;
        let mut group = Vec::with_capacity(state.waiting.len());
        while let Some(next) = state.waiting.pop_front_if(|next| {
            rows += next.insert.count;
            rows <= MAX_ROWS || group.is_empty()
        }) {
            state.rows -= next.insert.count;
            group.push(next);
        }
        group
    }

    /// Stores a group. If the server refuses it for what is in it, each insert is stored on its own, so
    /// that none fails for the rows of another.
    fn store(&self, group: Vec<Waiting>, store: &Store) {
        let waiting = group.into_iter().map(|w| (w.insert, w.done));
        let (inserts, calls): (Vec<_>, Vec<_>) = waiting.unzip();
        let stored = store.send(&inserts);
        let is_refused = stored.as_ref().is_err_and(is_refusal);
        for (insert, done) in inserts.iter().zip(calls) {
            // Whoever does not wait any longer is not told.
            let _ = done.send(match &stored {
                Err(_) if is_refused && inserts.len() > 1 => store.send(slice::from_ref(insert)),
                Err(error) => Err(again(error)),
                Ok(()) => Ok(()),
            });
        }
    }
}

/// Held by the thread that sends what is in line. When it is dropped, also after a panic, another goes
/// on with what came meanwhile.
struct Turn {
    line: Arc<Line>,
    server: Server,
    has_begun: Cell<bool>,
    late: u64,
}

impl Turn {
    /// One that was counted.
    fn new(line: &Arc<Line>, server: Server, state: &State) -> Self {
        Self {
            line: line.clone(),
            server,
            has_begun: false.into(),
            late: state.late,
        }
    }

    /// Whether what waits is for this one.
    fn goes_on(&self, state: &State) -> bool {
        self.late == state.late && state.is_enough_beside(state.turns - 1)
    }

    fn has_begun(&self) {
        self.has_begun.set(true);
    }

    /// Sends what is in line on another thread, and outside of the caller's request. It is none of the
    /// runtime's: all of those may be waiting in line.
    fn hand_over(self) {
        let runtime = Handle::current();
        let turn = Arc::new(Mutex::new(Some(self)));
        let same = turn.clone();
        let begun = thread::Builder::new().spawn({
            let runtime = runtime.clone();
            move || {
                let _entered = runtime.enter();
                let turn = same.guard().take();
                turn.into_iter().for_each(Self::send_all);
            }
        });
        if begun.is_err() {
            let turn = turn.guard().take();
            runtime.spawn_blocking(move || turn.into_iter().for_each(Self::send_all));
        }
    }

    fn send_all(self) {
        self.has_begun();
        let store = Store::new(self.server.clone());
        loop {
            let group = self.line.next(&self);
            if group.is_empty() {
                break;
            }
            self.line.store(group, &store);
        }
    }
}

impl Drop for Turn {
    fn drop(&mut self) {
        let mut state = self.line.0.guard();
        if self.late != state.late {
            return;
        }
        if self.has_begun.get() && self.goes_on(&state) {
            let next = Self::new(&self.line, self.server.clone(), &state);
            drop(state);
            return next.hand_over();
        }
        state.turns -= 1;
        if !self.has_begun.get() {
            // The server ends, and no thread takes over any more.
            state.rows = 0;
            drop(mem::take(&mut state.waiting));
        }
    }
}

/// The same failure for another insert of its group.
fn again(error: &rusqlite::Error) -> rusqlite::Error {
    let known = Failure::of(error);
    Failure {
        message: error.to_string(),
        is_transient: known.is_some_and(|failure| failure.is_transient),
        is_over_limit: known.is_some_and(|failure| failure.is_over_limit),
        is_unsent: known.is_some_and(|failure| failure.is_unsent),
    }
    .into()
}

/// Whether surely nothing was stored. Once an insert was sent, some of it may be, whatever the answer:
/// ClickHouse writes each partition and each materialized view on its own.
fn is_refusal(error: &rusqlite::Error) -> bool {
    Failure::of(error).is_some_and(|failure| failure.is_unsent)
}

fn panicked() -> rusqlite::Error {
    failure("storing the rows of several uploads panicked")
}

#[cfg(test)]
mod tests {
    use std::{
        io::{Read, Write},
        net::TcpListener,
        sync::mpsc,
    };

    use super::*;
    use crate::db::remote::clickhouse::native::Types;

    /// A server that takes inserts, and answers each once it gets something to say.
    fn server() -> (Store, mpsc::Receiver<usize>, mpsc::Sender<&'static str>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let (came, comes) = mpsc::channel();
        let (say, said) = mpsc::channel::<&str>();
        let said = Arc::new(Mutex::new(said));
        thread::spawn(move || {
            for stream in listener.incoming() {
                let (mut stream, came, said) = (stream.unwrap(), came.clone(), said.clone());
                thread::spawn(move || {
                    let mut request = vec![0; 1 << 16];
                    let length = stream.read(&mut request).unwrap();
                    if came.send(length).is_err() {
                        return;
                    }
                    let Ok(status) = said.guard().recv() else {
                        return;
                    };
                    let answer = format!(
                        "HTTP/1.1 {status}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    );
                    stream.write_all(answer.as_bytes()).unwrap();
                });
            }
        });
        let store = Store::at(&url);
        let types = Types::new([("name", "String")].into_iter());
        let mut tables = store.server.tables.guard();
        tables.insert("t".into(), types.into());
        drop(tables);
        store.server.insert_settings.get_or_init(Vec::new);
        (store, comes, say)
    }

    fn insert(store: &Store) -> Sending {
        insert_many(store, 1)
    }

    fn insert_many(store: &Store, rows: usize) -> Sending {
        store.begin();
        for _ in 0..rows {
            let row = vec!["x".into()];
            store.execute("INSERT INTO t(name) VALUES(?)", row).unwrap();
        }
        store.flush_later().unwrap().pop().unwrap()
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn what_comes_meanwhile_is_sent_together() {
        let (store, comes, say) = server();
        let first = insert(&store);
        comes.recv().unwrap();
        let others: Vec<_> = (0..5).map(|_| insert(&store)).collect();
        say.send("200 OK").unwrap();
        first.stored().await.unwrap();
        comes.recv().unwrap();
        say.send("200 OK").unwrap();
        for other in others {
            other.stored().await.unwrap();
        }
        let last = insert(&store);
        comes.recv().unwrap();
        say.send("500 Internal Server Error").unwrap();
        assert!(last.stored().await.is_err());
        assert!(comes.try_recv().is_err());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn many_rows_do_not_wait_for_those_before() {
        let (store, comes, say) = server();
        let mut all = vec![insert(&store)];
        comes.recv().unwrap();
        let few = 500;
        for turn in 2..=MAX_TURNS + 1 {
            all.push(insert_many(&store, few));
            let next = comes.recv_timeout(Duration::from_millis(100));
            assert!(next.is_err(), "{few} rows wait");
            for _ in 0..ROWS_FOR_NEXT / few {
                all.push(insert_many(&store, few));
            }
            let next = comes.recv_timeout(Duration::from_secs(1));
            assert_eq!(next.is_ok(), turn <= MAX_TURNS, "{turn}");
        }
        for _ in 0..=MAX_TURNS {
            say.send("200 OK").unwrap();
        }
        for insert in all {
            insert.stored().await.unwrap();
        }
        comes.recv().unwrap();
        assert!(comes.try_recv().is_err());
        let last = insert(&store);
        comes.recv().unwrap();
        say.send("200 OK").unwrap();
        last.stored().await.unwrap();
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_group_that_hangs_holds_up_nobody() {
        let (store, comes, say) = server();
        let hanging = insert(&store);
        comes.recv().unwrap();
        let other = tokio::spawn(insert(&store).stored());
        comes.recv_timeout(2 * LATE).unwrap();
        let next = insert(&store);
        say.send("200 OK").unwrap();
        say.send("200 OK").unwrap();
        other.await.unwrap().unwrap();
        hanging.stored().await.unwrap();
        comes.recv().unwrap();
        say.send("200 OK").unwrap();
        next.stored().await.unwrap();
    }

    #[test]
    fn a_thread_sends_what_no_other_can() {
        let mut runtime = tokio::runtime::Builder::new_current_thread();
        let runtime = runtime.enable_time().max_blocking_threads(1).build();
        let sent = async {
            let wait = || Sending::alone(|| Err(failure("sent"))).wait();
            let sent = tokio::task::spawn_blocking(wait);
            timeout(LATE, sent).await.expect("nobody sends it").unwrap()
        };
        assert_eq!(
            runtime.unwrap().block_on(sent).unwrap_err().to_string(),
            "sent"
        );
    }

    #[test]
    fn threads_that_wait_do_not_keep_the_turn_from_starting() {
        let mut runtime = tokio::runtime::Builder::new_multi_thread();
        let runtime = runtime.worker_threads(1).enable_all();
        let runtime = runtime.max_blocking_threads(2).build().unwrap();
        let (store, comes, say) = server();
        let all: Vec<_> = (0..6)
            .map(|_| {
                let store = store.writer();
                runtime.spawn_blocking(move || {
                    store.begin();
                    let row = vec!["x".into()];
                    store.execute("INSERT INTO t(name) VALUES(?)", row)?;
                    store.flush()
                })
            })
            .collect();
        comes.recv().unwrap();
        // The second one is in line by then, and the others wait for a thread.
        thread::sleep(Duration::from_millis(100));
        for _ in 0..all.len() {
            say.send("200 OK").unwrap();
        }
        let stored = async {
            for one in all {
                one.await.unwrap().unwrap();
            }
        };
        let done = runtime.block_on(async { timeout(LATE * 3, stored).await });
        runtime.shutdown_background();
        assert!(done.is_ok(), "all wait for a turn that has no thread");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_thread_waits_like_a_task() {
        let (store, comes, say) = server();
        for status in ["200 OK", "500 Internal Server Error"] {
            say.send(status).unwrap();
            let store = store.writer();
            let stored = tokio::task::spawn_blocking(move || {
                store.begin();
                let row = vec!["x".into()];
                store.execute("INSERT INTO t(name) VALUES(?)", row)?;
                store.flush()
            });
            assert_eq!(stored.await.unwrap().is_ok(), status == "200 OK");
            comes.recv().unwrap();
        }
    }
}
