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
    time::{Duration, Instant},
};

use rusqlite::Result;
use tokio::{
    runtime::Handle,
    sync::oneshot::{self, Receiver, Sender},
    time::timeout,
};

use super::{Server, Store, insert::Closed};
use crate::{
    db::{
        remote::{Failure, failure},
        upcoming,
    },
    monitoring, readers,
    unwind::Lock,
};

/// Large inserts are sent alone, so that nobody waits long for the rows of others.
const MAX_ROWS: usize = 20_000;
/// Whoever waited so long no longer relies on the group before it: a server that does not answer may
/// take minutes to be given up.
const LATE: Duration = Duration::from_secs(2);
/// A group waits for uploads that are being read, for this part of the time that the one before took.
/// The server that stores them has nothing to do meanwhile.
const PATIENCE: u32 = 4;
const LONGEST_PATIENCE: Duration = Duration::from_millis(5);

/// The inserts with one statement. The first is sent at once, and those that come meanwhile together
/// when it is stored.
#[derive(Default)]
pub struct Line(Mutex<State>);

#[derive(Default)]
struct State {
    waiting: VecDeque<Waiting>,
    /// How many threads send what is in line. More than one only if one is late.
    turns: usize,
    /// How long the last group took.
    last: Duration,
    /// The number of the insert that came last.
    count: u64,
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
}

impl Sending {
    /// An insert that `send` sends on a thread of its own.
    pub fn alone(send: impl FnOnce() -> Result<()> + Send + 'static) -> Self {
        let (done, result) = oneshot::channel();
        drop(monitoring::blocking(move || done.send(send())));
        Self {
            done: result,
            place: None,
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
                state.turns += 1;
                drop(state);
                Turn::new(&line, server).hand_over();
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
            upcoming::arrived();
            return store.send(slice::from_ref(&insert));
        }
        match self.enter(insert, &store.server) {
            Ok(sending) => sending.wait(),
            Err(insert) => {
                let turn = Turn::new(self, store.server.clone());
                turn.has_begun();
                upcoming::arrived();
                self.timed(|| store.send(slice::from_ref(&insert)))
            }
        }
    }

    /// Has an insert sent, by another thread if nothing else is.
    pub fn send_later(self: &Arc<Self>, insert: Closed, store: &Store) -> Sending {
        let insert = match self.enter(insert, &store.server) {
            Ok(sending) => return sending,
            Err(insert) => insert,
        };
        upcoming::arrived();
        let (turn, store) = (Turn::new(self, store.server.clone()), store.writer());
        Sending::alone(move || {
            turn.has_begun();
            turn.line.timed(|| store.send(slice::from_ref(&insert)))
        })
    }

    /// Adds an insert to the line, unless nothing is being sent: then it has the turn.
    fn enter(self: &Arc<Self>, insert: Closed, server: &Server) -> Result<Sending, Box<Closed>> {
        let mut state = self.0.guard();
        if state.turns == 0 {
            state.turns = 1;
            return Err(insert.into());
        }
        state.count += 1;
        let number = state.count;
        let (done, result) = oneshot::channel();
        state.waiting.push_back(Waiting {
            number,
            insert,
            done,
        });
        drop(state);
        // Not before it is in line: the group that waits for it would leave without it.
        upcoming::arrived();
        Ok(Sending {
            done: result,
            place: Some((self.clone(), server.clone(), number)),
        })
    }

    /// The next group, for which this waits a little if it could be larger.
    fn next(&self) -> Vec<Waiting> {
        let rows = |state: &State| -> usize { state.waiting.iter().map(|w| w.insert.count).sum() };
        let state = self.0.guard();
        if (1..MAX_ROWS).contains(&rows(&state)) {
            let patience = (state.last / PATIENCE).min(LONGEST_PATIENCE);
            drop(state);
            upcoming::wait_for_upcoming(patience);
        } else {
            drop(state);
        }
        let mut state = self.0.guard();
        let mut rows = 0;
        let mut group = Vec::with_capacity(state.waiting.len());
        while let Some(next) = state.waiting.pop_front_if(|next| {
            rows += next.insert.count;
            rows <= MAX_ROWS || group.is_empty()
        }) {
            group.push(next);
        }
        group
    }

    fn timed(&self, send: impl FnOnce() -> Result<()>) -> Result<()> {
        let begun = Instant::now();
        let sent = send();
        self.0.guard().last = begun.elapsed();
        sent
    }

    /// Stores a group. If the server refuses it for what is in it, each insert is stored on its own, so
    /// that none fails for the rows of another.
    fn store(&self, group: Vec<Waiting>, store: &Store) {
        let waiting = group.into_iter().map(|w| (w.insert, w.done));
        let (inserts, calls): (Vec<_>, Vec<_>) = waiting.unzip();
        let stored = self.timed(|| store.send(&inserts));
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
}

impl Turn {
    fn new(line: &Arc<Line>, server: Server) -> Self {
        Self {
            line: line.clone(),
            server,
            has_begun: false.into(),
        }
    }

    fn has_begun(&self) {
        self.has_begun.set(true);
    }

    /// Sends what is in line on another thread, and outside of the caller's request.
    fn hand_over(self) {
        drop(tokio::task::spawn_blocking(move || {
            self.has_begun();
            let store = Store::new(self.server.clone());
            loop {
                let group = self.line.next();
                if group.is_empty() {
                    break;
                }
                self.line.store(group, &store);
            }
        }));
    }
}

impl Drop for Turn {
    fn drop(&mut self) {
        let mut state = self.line.0.guard();
        if self.has_begun.get() && !state.waiting.is_empty() {
            drop(state);
            return Self::new(&self.line, self.server.clone()).hand_over();
        }
        state.turns -= 1;
        if !self.has_begun.get() {
            // The server ends, and no thread takes over any more.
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
        thread::spawn(move || {
            for stream in listener.incoming() {
                let mut stream = stream.unwrap();
                let mut request = vec![0; 1 << 16];
                let length = stream.read(&mut request).unwrap();
                if came.send(length).is_err() {
                    return;
                }
                let Ok(status) = said.recv() else { return };
                let answer =
                    format!("HTTP/1.1 {status}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                stream.write_all(answer.as_bytes()).unwrap();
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
        store.begin();
        let row = vec!["x".into()];
        store.execute("INSERT INTO t(name) VALUES(?)", row).unwrap();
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
    async fn a_group_that_hangs_holds_up_nobody() {
        let (store, comes, say) = server();
        let _hanging = insert(&store);
        comes.recv().unwrap();
        let other = tokio::spawn(insert(&store).stored());
        // The server takes one connection after the other, so both are answered now.
        tokio::time::sleep(LATE + Duration::from_millis(200)).await;
        say.send("200 OK").unwrap();
        say.send("200 OK").unwrap();
        other.await.unwrap().unwrap();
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
