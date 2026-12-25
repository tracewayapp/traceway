//! How long the embedded databases are waited for: each is one connection behind a mutex.

use std::{
    sync::{
        Mutex, MutexGuard, TryLockError,
        atomic::{AtomicU64, Ordering},
    },
    time::{Duration, Instant},
};

use crate::db::reset::{self, Reset};

#[cfg(not(feature = "pgch"))]
use super::sql;

#[derive(Default)]
pub struct Pool {
    #[cfg_attr(feature = "pgch", allow(dead_code))]
    name: &'static str,
    waits: AtomicU64,
    waited_ns: AtomicU64,
}

pub static MAIN_POOL: Pool = Pool::new("main");
#[cfg(not(feature = "pgch"))]
pub static TELEMETRY_POOL: Pool = Pool::new("telemetry");

/// Statements of this thread are the telemetry database's from now on, as after locking it.
#[cfg(not(feature = "pgch"))]
pub fn telemetry_reads() {
    sql::namespace(TELEMETRY_POOL.name);
}

impl Pool {
    const fn new(name: &'static str) -> Self {
        Self {
            name,
            waits: AtomicU64::new(0),
            waited_ns: AtomicU64::new(0),
        }
    }

    pub fn lock<'a, T: Reset>(&self, connection: &'a Mutex<T>) -> crate::Result<MutexGuard<'a, T>> {
        #[cfg(not(feature = "pgch"))]
        sql::namespace(self.name);
        if !taken(connection) {
            return Ok(reset::connection(connection));
        }
        let started = Instant::now();
        let guard = reset::connection(connection);
        self.waits.fetch_add(1, Ordering::Relaxed);
        self.waited_ns
            .fetch_add(started.elapsed().as_nanos() as u64, Ordering::Relaxed);
        Ok(guard)
    }

    /// Connections in use, waits, and milliseconds waited.
    pub fn stats<T>(&self, connection: &Mutex<T>) -> (u64, u64, u64) {
        let waited = Duration::from_nanos(self.waited_ns.load(Ordering::Relaxed));
        (
            taken(connection).into(),
            self.waits.load(Ordering::Relaxed),
            waited.as_millis() as u64,
        )
    }
}

fn taken<T>(connection: &Mutex<T>) -> bool {
    matches!(connection.try_lock(), Err(TryLockError::WouldBlock))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_contended_lock_counts_one_wait() {
        let pool = Pool::default();
        let connection = Mutex::new(());
        std::thread::scope(|scope| {
            let held = connection.lock().unwrap();
            let waiting = scope.spawn(|| drop(pool.lock(&connection).unwrap()));
            std::thread::sleep(Duration::from_millis(30));
            assert_eq!(pool.stats(&connection).0, 1);
            drop(held);
            waiting.join().unwrap();
        });
        let (busy, waits, waited) = pool.stats(&connection);
        assert_eq!((busy, waits), (0, 1));
        assert!(waited >= 20);
        drop(pool.lock(&connection).unwrap());
        assert_eq!(pool.stats(&connection).1, 1);
    }
}
