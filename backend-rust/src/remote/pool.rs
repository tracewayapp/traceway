//! Read-only sessions of the main database. Writes keep the one session they always had, so their
//! transactions stay serialized as in the embedded builds; a lookup takes a session of its own and
//! never waits for them. The sessions are opened read-only: a write that ends up here is an error.
use super::*;
use std::sync::{
    Condvar, Mutex,
    atomic::{AtomicU64, Ordering},
};
use std::time::{Duration, Instant};

// With the writer, the 25 connections Go's pool opens.
pub const READERS: usize = 24;
const PATIENCE: Duration = Duration::from_secs(30);

#[derive(Default)]
struct State {
    idle: Vec<postgres::Store>,
    open: usize,
}
#[derive(Default)]
pub struct Readers {
    state: Mutex<State>,
    freed: Condvar,
    waits: AtomicU64,
    wait_ns: AtomicU64,
}
pub struct Reader<'a> {
    pool: &'a Readers,
    db: Option<Connection>,
}
impl Deref for Reader<'_> {
    type Target = Connection;
    fn deref(&self) -> &Connection {
        self.db.as_ref().expect("a reader holds its session")
    }
}
impl std::ops::DerefMut for Reader<'_> {
    fn deref_mut(&mut self) -> &mut Connection {
        self.db.as_mut().expect("a reader holds its session")
    }
}
impl Drop for Reader<'_> {
    fn drop(&mut self) {
        let Some(Connection::Pg(db)) = self.db.take() else {
            return;
        };
        db.rollback();
        self.pool.put(db.alive().then_some(db));
    }
}

impl Readers {
    fn state(&self) -> std::sync::MutexGuard<'_, State> {
        crate::unwind::Lock::guard(&self.state)
    }
    fn put(&self, db: Option<postgres::Store>) {
        let mut state = self.state();
        match db {
            Some(db) => state.idle.push(db),
            None => state.open -= 1,
        }
        drop(state);
        self.freed.notify_one();
    }
    pub fn get(&self) -> Result<Reader<'_>> {
        let started = Instant::now();
        let mut waited = false;
        let mut state = self.state();
        loop {
            if let Some(db) = state.idle.pop() {
                drop(state);
                if waited {
                    self.waited(started);
                }
                if db.alive() {
                    return Ok(self.lease(db));
                }
                // One dead session usually means a restarted server, so its neighbours are dead too.
                drop(db);
                return self.open();
            }
            if state.open < READERS {
                state.open += 1;
                drop(state);
                if waited {
                    self.waited(started);
                }
                return self.open();
            }
            let left = PATIENCE.saturating_sub(started.elapsed());
            if left.is_zero() {
                self.waited(started);
                return Err(failure(format!(
                    "{}: no session was free for {PATIENCE:?}",
                    postgres::UNAVAILABLE
                )));
            }
            waited = true;
            state = self
                .freed
                .wait_timeout(state, left)
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .0;
        }
    }
    fn waited(&self, since: Instant) {
        self.waits.fetch_add(1, Ordering::Relaxed);
        self.wait_ns
            .fetch_add(since.elapsed().as_nanos() as u64, Ordering::Relaxed);
    }
    // The caller has counted the session as open already.
    fn open(&self) -> Result<Reader<'_>> {
        postgres::Store::connect(true)
            .map(|db| self.lease(db))
            .inspect_err(|_| self.put(None))
    }
    fn lease(&self, db: postgres::Store) -> Reader<'_> {
        Reader {
            pool: self,
            db: Some(Connection::Pg(db)),
        }
    }
    /// Sessions open, sessions in use, waits and nanoseconds waited.
    pub fn stats(&self) -> (u64, u64, u64, u64) {
        let state = self.state();
        (
            state.open as u64,
            (state.open - state.idle.len()) as u64,
            self.waits.load(Ordering::Relaxed),
            self.wait_ns.load(Ordering::Relaxed),
        )
    }
}

static LEASED: AtomicU64 = AtomicU64::new(0);

/// ClickHouse is spoken to over HTTP, one request per statement, so every user gets a client with
/// batches of its own and none waits for another's insert.
pub struct Lease(Connection);
impl Lease {
    pub fn new(db: Connection) -> Self {
        LEASED.fetch_add(1, Ordering::Relaxed);
        Self(db)
    }
    pub fn in_use() -> u64 {
        LEASED.load(Ordering::Relaxed)
    }
}
impl Drop for Lease {
    fn drop(&mut self) {
        LEASED.fetch_sub(1, Ordering::Relaxed);
    }
}
impl Deref for Lease {
    type Target = Connection;
    fn deref(&self) -> &Connection {
        &self.0
    }
}
impl std::ops::DerefMut for Lease {
    fn deref_mut(&mut self) -> &mut Connection {
        &mut self.0
    }
}
