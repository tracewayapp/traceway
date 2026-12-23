//! What a user of the remote databases holds: a read-only PostgreSQL session of its own, or a
//! ClickHouse client. A write that ends up on the first is an error.
use super::*;
use postgres::Role;
use std::sync::atomic::{AtomicU64, Ordering};

// With the writer, the 25 connections Go's pool opens.
pub const READERS: usize = 14;
pub const LOOKUPS: usize = 6;
pub const SIGNUPS: usize = 4;

impl crate::pool::Session for Connection {
    fn usable(&self) -> bool {
        matches!(self, Self::Pg(db) if db.alive())
    }
    fn settle(&mut self) -> bool {
        self.rollback();
        self.usable()
    }
}
pub fn readers() -> crate::pool::Pool<Connection> {
    crate::pool::Pool::new(READERS, || {
        Ok(Connection::Pg(postgres::Store::connect(Role::Reader)?))
    })
}
/// Writers for transactions that wait for another service, such as one that creates the payment
/// provider's customer of a new organization. The one writer everyone else shares never does.
pub fn signups() -> crate::pool::Pool<Connection> {
    crate::pool::Pool::new(SIGNUPS, || {
        Ok(Connection::Pg(postgres::Store::connect(Role::Writer)?))
    })
}
/// Of their own, so that uploads do not wait behind pages.
pub fn lookups() -> crate::pool::Pool<Connection> {
    crate::pool::Pool::new(LOOKUPS, || {
        Ok(Connection::Pg(postgres::Store::connect(Role::Lookup)?))
    })
    .patience(std::time::Duration::from_secs(2))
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
