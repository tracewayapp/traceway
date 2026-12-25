//! What outlives a panic: a request or a pass of a worker that fails takes nothing down with it, not a
//! thread, a lock or a transaction.

use std::{
    panic::{AssertUnwindSafe, catch_unwind},
    sync::{Arc, Mutex, MutexGuard},
    thread,
};

/// One pass of a background worker: a panic ends the pass, never the worker.
pub fn tick<T>(pass: impl FnOnce() -> T) -> Option<T> {
    catch_unwind(AssertUnwindSafe(pass)).ok()
}

/// Work that outlives the request which starts it. The caller does it when the system gives no thread.
pub fn detached(work: impl FnOnce() + Send + 'static) {
    fn run(work: &Mutex<Option<impl FnOnce()>>) {
        let work = work.guard().take();
        if let Some(work) = work {
            work();
        }
    }
    let work = Arc::new(Mutex::new(Some(work)));
    let theirs = work.clone();
    if thread::Builder::new().spawn(move || run(&theirs)).is_err() {
        run(&work);
    }
}

/// Locks a mutex, also after a panic of whoever held it.
pub trait Lock<T> {
    fn guard(&self) -> MutexGuard<'_, T>;
}

impl<T> Lock<T> for Mutex<T> {
    fn guard(&self) -> MutexGuard<'_, T> {
        self.lock().unwrap_or_else(|poisoned| {
            self.clear_poison();
            poisoned.into_inner()
        })
    }
}

/// A connection whose holder panicked: drop the transaction it may still have open.
pub trait Reset {
    fn reset(&mut self);
}

impl Reset for rusqlite::Connection {
    fn reset(&mut self) {
        if !self.is_autocommit() {
            let _ = self.execute_batch("ROLLBACK");
        }
    }
}

impl Reset for () {
    fn reset(&mut self) {}
}

#[cfg(feature = "duckdb")]
impl Reset for duckdb::Connection {
    fn reset(&mut self) {
        if !self.is_autocommit() {
            let _ = self.execute_batch("ROLLBACK");
        }
    }
}

#[cfg(feature = "pgch")]
impl Reset for crate::db::remote::Connection {
    fn reset(&mut self) {
        self.rollback()
    }
}

/// Like `guard`, and a connection a panic left poisoned is rolled back before it is handed out.
pub fn connection<T: Reset>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poisoned| {
        mutex.clear_poison();
        let mut guard = poisoned.into_inner();
        guard.reset();
        guard
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_panic_leaves_the_connection_usable_and_rolled_back() {
        let db = Mutex::new(rusqlite::Connection::open_in_memory().unwrap());
        connection(&db)
            .execute_batch("CREATE TABLE t(x INTEGER)")
            .unwrap();
        let _ = std::thread::scope(|s| {
            s.spawn(|| {
                let g = connection(&db);
                g.execute_batch("BEGIN; INSERT INTO t VALUES (1);").unwrap();
                panic!("handler failed");
            })
            .join()
        });
        assert!(db.is_poisoned());
        let g = connection(&db);
        assert!(g.is_autocommit());
        let n: i64 = g
            .query_row("SELECT count(*) FROM t", [], |r| r.get(0))
            .unwrap();
        assert_eq!(n, 0);
        drop(g);
        assert!(!db.is_poisoned());
    }

    #[test]
    fn a_poisoned_pool_still_hands_out_its_connection_and_counts_waits() {
        let pool = crate::monitoring::Pool::default();
        let db = Mutex::new(rusqlite::Connection::open_in_memory().unwrap());
        let _ = std::thread::scope(|s| {
            s.spawn(|| {
                let g = pool.lock(&db).unwrap();
                g.execute_batch("BEGIN").unwrap();
                panic!("handler failed");
            })
            .join()
        });
        let held = pool.lock(&db).unwrap();
        assert!(held.is_autocommit());
        std::thread::scope(|s| {
            let t = s.spawn(|| drop(pool.lock(&db).unwrap()));
            std::thread::sleep(std::time::Duration::from_millis(30));
            drop(held);
            t.join().unwrap();
        });
        assert_eq!(pool.stats(&db).1, 1);
    }

    #[test]
    fn a_panicking_pass_leaves_the_worker_running() {
        let mut passes = 0;
        for pass in 0..3 {
            let done = tick(|| {
                passes += 1;
                assert_ne!(pass, 1, "pass failed");
            });
            assert_eq!(done.is_some(), pass != 1);
        }
        assert_eq!(passes, 3);
    }

    #[test]
    fn guard_recovers_a_poisoned_mutex() {
        let m = Mutex::new(1);
        let _ = std::thread::scope(|s| {
            s.spawn(|| {
                let mut g = m.guard();
                *g = 2;
                panic!("boom");
            })
            .join()
        });
        assert_eq!(*m.guard(), 2);
        assert!(!m.is_poisoned());
    }
}
