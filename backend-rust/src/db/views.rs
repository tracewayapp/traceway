//! Reads of an embedded telemetry database. Each has a connection of its own, so neither ingest nor
//! another page waits for it, and one that takes too long or lost its reader is interrupted.

use std::{
    collections::BTreeMap,
    ops::{Deref, DerefMut},
    sync::{Condvar, Mutex, Once, PoisonError},
    thread,
    time::{Duration, Instant},
};

use crate::{
    db::{
        pool::{Leased, Pool, Session},
        reset::Reset,
        telemetry,
    },
    error::{Result, internal},
    monitoring,
    scope::Scope,
    unwind::Lock,
};

/// How many pages read at once.
pub const READERS: usize = 4;
/// For pages that set no limit of their own. Past this, whoever asked has long given up.
const PATIENCE: Duration = Duration::from_secs(300);

impl Session for telemetry::Connection {
    fn settle(&mut self) -> bool {
        Reset::reset(self);
        self.is_autocommit()
    }
}

pub type Views = Pool<telemetry::Connection>;

pub fn open(db: &telemetry::Connection, path: &str) -> anyhow::Result<Views> {
    let connect = telemetry::reader(db, path)?;
    Ok(Pool::new(READERS, move || connect().map_err(internal)))
}

pub struct View<'a> {
    // Dropped first: an interrupt must not reach the connection's next user.
    _limit: Limit,
    db: Leased<'a, telemetry::Connection>,
}

impl Deref for View<'_> {
    type Target = telemetry::Connection;
    fn deref(&self) -> &telemetry::Connection {
        &self.db
    }
}

impl DerefMut for View<'_> {
    fn deref_mut(&mut self) -> &mut telemetry::Connection {
        &mut self.db
    }
}

/// Reads end at `until`.
pub fn view(pool: &Views, until: Option<Instant>) -> Result<View<'_>> {
    let db = pool.get()?;
    monitoring::telemetry_reads();
    Ok(View {
        _limit: Limit::new(until.unwrap_or_else(|| Instant::now() + PATIENCE), &db),
        db,
    })
}

#[cfg(feature = "duckdb")]
type Interrupt = std::sync::Arc<duckdb::InterruptHandle>;
#[cfg(not(feature = "duckdb"))]
type Interrupt = rusqlite::InterruptHandle;

struct Watched {
    until: Instant,
    request: Option<Scope>,
    interrupt: Interrupt,
}

#[derive(Default)]
struct Watch {
    next: u64,
    running: BTreeMap<u64, Watched>,
}
static WATCH: Mutex<Watch> = Mutex::new(Watch {
    next: 0,
    running: BTreeMap::new(),
});
static ADDED: Condvar = Condvar::new();

/// Ends what `db` reads past `until`, for as long as it is held.
pub struct Limit(u64);

impl Limit {
    pub fn new(until: Instant, db: &telemetry::Connection) -> Self {
        static WATCHER: Once = Once::new();
        WATCHER.call_once(|| {
            thread::Builder::new()
                .name("read-limits".into())
                .spawn(enforce)
                .expect("the thread that ends long reads starts");
        });
        let watched = Watched {
            until,
            request: Scope::current(),
            #[cfg(feature = "duckdb")]
            interrupt: db.interrupt_handle(),
            #[cfg(not(feature = "duckdb"))]
            interrupt: db.get_interrupt_handle(),
        };
        let mut watch = WATCH.guard();
        watch.next += 1;
        let id = watch.next;
        watch.running.insert(id, watched);
        drop(watch);
        ADDED.notify_one();
        Self(id)
    }
}

impl Drop for Limit {
    fn drop(&mut self) {
        WATCH.guard().running.remove(&self.0);
    }
}

fn enforce() {
    loop {
        let mut watch = WATCH.guard();
        while watch.running.is_empty() {
            watch = ADDED.wait(watch).unwrap_or_else(PoisonError::into_inner);
        }
        // An interrupt ends the statement that is running, so it is repeated until the reader is done.
        for read in watch.running.values() {
            if Instant::now() > read.until || read.request.as_ref().is_some_and(Scope::abandoned) {
                read.interrupt.interrupt();
            }
        }
        drop(watch);
        thread::sleep(Duration::from_millis(200));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const LONG: &str = "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<2000000000) SELECT count(*) FROM n";

    #[test]
    fn a_long_read_is_interrupted_and_its_connection_reused() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("t.db");
        let path = path.to_str().unwrap();
        let db = telemetry::open(path).unwrap();
        let views = open(&db, path).unwrap();
        let started = Instant::now();
        let slow = view(&views, Some(started + Duration::from_millis(300))).unwrap();
        let error = slow
            .query_row(LONG, [], |r| r.get::<_, i64>(0))
            .map_err(crate::Error::from)
            .unwrap_err();
        assert_eq!(error.status(), 504, "{error}");
        assert!(started.elapsed() < Duration::from_secs(5));
        drop(slow);
        // Another reader sees what is written while it holds its connection.
        let read = view(&views, None).unwrap();
        let count = || {
            read.query_row("SELECT count(*) FROM archived_exceptions", [], |r| {
                r.get::<_, i64>(0)
            })
            .unwrap()
        };
        assert_eq!(count(), 0);
        db.execute_batch("INSERT INTO archived_exceptions(project_id,exception_hash,archived_at) VALUES('p','h','2026-01-01')")
            .unwrap();
        assert_eq!(count(), 1);
        assert_eq!(views.stats().open, 1);
    }

    #[cfg(not(feature = "duckdb"))]
    #[test]
    fn a_view_cannot_write() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("t.db");
        let path = path.to_str().unwrap();
        let views = open(&telemetry::open(path).unwrap(), path).unwrap();
        let view = view(&views, None).unwrap();
        assert!(view.execute("DELETE FROM archived_exceptions", []).is_err());
    }
}
