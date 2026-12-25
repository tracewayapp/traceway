//! Connections outlive a panic of whoever held them.

use std::sync::{Mutex, MutexGuard};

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
}
