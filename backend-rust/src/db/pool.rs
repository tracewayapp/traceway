//! Sessions for reads, opened when they are first needed and kept. Writes have a session of their own,
//! so no lookup waits for one.

use std::{
    ops::{Deref, DerefMut},
    sync::{
        Condvar, Mutex, PoisonError,
        atomic::{AtomicU64, Ordering},
    },
    time::{Duration, Instant},
};

use crate::{
    error::{Result, internal},
    unwind::Lock,
};

const PATIENCE: Duration = Duration::from_secs(30);

pub trait Session: Send {
    /// Asked when an idle one is about to be used again.
    fn usable(&self) -> bool {
        true
    }

    /// Undoes what a user left open, which may have panicked. False closes the session.
    fn settle(&mut self) -> bool;
}

/// How a pool is used, waits counted since the start.
#[derive(Clone, Copy, Debug)]
pub struct Stats {
    pub open: usize,
    pub in_use: usize,
    pub waits: u64,
    pub waited: Duration,
}

struct State<T> {
    idle: Vec<T>,
    open: usize,
}

pub struct Pool<T> {
    size: usize,
    patience: Duration,
    connect: Box<dyn Fn() -> Result<T> + Send + Sync>,
    state: Mutex<State<T>>,
    freed: Condvar,
    waits: AtomicU64,
    wait_ns: AtomicU64,
}

/// A session for as long as it is held.
pub struct Leased<'a, T: Session> {
    pool: &'a Pool<T>,
    held: Option<T>,
}

impl<T: Session> Deref for Leased<'_, T> {
    type Target = T;
    fn deref(&self) -> &T {
        self.held.as_ref().expect("a lease holds its session")
    }
}

impl<T: Session> DerefMut for Leased<'_, T> {
    fn deref_mut(&mut self) -> &mut T {
        self.held.as_mut().expect("a lease holds its session")
    }
}

impl<T: Session> Drop for Leased<'_, T> {
    fn drop(&mut self) {
        if let Some(mut session) = self.held.take() {
            let keep = session.settle();
            self.pool.put(keep.then_some(session));
        }
    }
}

impl<T: Session> Pool<T> {
    pub fn new(size: usize, connect: impl Fn() -> Result<T> + Send + Sync + 'static) -> Self {
        Self {
            size,
            patience: PATIENCE,
            connect: Box::new(connect),
            state: Mutex::new(State {
                idle: vec![],
                open: 0,
            }),
            freed: Condvar::new(),
            waits: AtomicU64::new(0),
            wait_ns: AtomicU64::new(0),
        }
    }

    #[cfg(feature = "pgch")]
    pub fn patience(self, patience: Duration) -> Self {
        Self { patience, ..self }
    }

    fn put(&self, session: Option<T>) {
        let mut state = self.state.guard();
        match session {
            Some(session) => state.idle.push(session),
            // One dead session usually means a restarted or stuck server, so its neighbours are dead too.
            None => {
                state.open -= 1 + state.idle.len();
                state.idle.clear();
            }
        }
        drop(state);
        self.freed.notify_one();
    }

    pub fn get(&self) -> Result<Leased<'_, T>> {
        let started = Instant::now();
        let mut waited = false;
        let mut state = self.state.guard();
        loop {
            let idle = state.idle.pop();
            if idle.is_some() || state.open < self.size {
                state.open += usize::from(idle.is_none());
                drop(state);
                if waited {
                    self.waited(started);
                }
                return match idle.filter(Session::usable) {
                    Some(session) => Ok(self.lease(session)),
                    None => (self.connect)()
                        .map(|session| self.lease(session))
                        .inspect_err(|_| self.put(None)),
                };
            }
            let left = self.patience.saturating_sub(started.elapsed());
            if left.is_zero() {
                self.waited(started);
                return Err(internal(format!(
                    "no database session was free for {:?}",
                    self.patience
                ))
                .retry_after(2));
            }
            waited = true;
            state = self
                .freed
                .wait_timeout(state, left)
                .unwrap_or_else(PoisonError::into_inner)
                .0;
        }
    }

    fn waited(&self, since: Instant) {
        self.waits.fetch_add(1, Ordering::Relaxed);
        self.wait_ns
            .fetch_add(since.elapsed().as_nanos() as u64, Ordering::Relaxed);
    }

    fn lease(&self, session: T) -> Leased<'_, T> {
        Leased {
            pool: self,
            held: Some(session),
        }
    }

    pub fn stats(&self) -> Stats {
        let state = self.state.guard();
        Stats {
            open: state.open,
            in_use: state.open - state.idle.len(),
            waits: self.waits.load(Ordering::Relaxed),
            waited: Duration::from_nanos(self.wait_ns.load(Ordering::Relaxed)),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::error::err;

    struct Fake(u32, bool);
    impl Session for Fake {
        fn usable(&self) -> bool {
            self.1
        }
        fn settle(&mut self) -> bool {
            self.1 = self.0 != 2;
            self.0 != 3
        }
    }

    #[test]
    fn sessions_are_kept_replaced_and_waited_for() {
        let opened = std::sync::Arc::new(AtomicU64::new(0));
        let count = opened.clone();
        let pool = Pool::new(2, move || {
            Ok(Fake(count.fetch_add(1, Ordering::Relaxed) as u32 + 1, true))
        });
        assert_eq!(pool.get().unwrap().0, 1);
        let first = pool.get().unwrap();
        assert_eq!(first.0, 1);
        // The second is unusable when it comes back, so its slot opens the third, which closes.
        assert_eq!(pool.get().unwrap().0, 2);
        assert_eq!(pool.get().unwrap().0, 3);
        assert_eq!(pool.stats().open, 1);
        let fourth = pool.get().unwrap();
        assert_eq!((fourth.0, pool.stats().in_use), (4, 2));
        std::thread::scope(|s| {
            let waiting = s.spawn(|| pool.get().unwrap().0);
            std::thread::sleep(Duration::from_millis(20));
            drop(first);
            assert_eq!(waiting.join().unwrap(), 1);
        });
        assert_eq!(pool.stats().waits, 1);
    }

    #[test]
    fn a_failed_connect_frees_its_slot() {
        let pool = Pool::<Fake>::new(1, || Err(err(500, "down")));
        for _ in 0..3 {
            assert!(pool.get().is_err());
        }
        assert_eq!(pool.stats().open, 0);
    }
}
