//! What a user of the databases holds: a read-only PostgreSQL session of its own, on which a write is an
//! error, or a ClickHouse client.

use std::{
    ops::{Deref, DerefMut},
    sync::atomic::{AtomicU64, Ordering},
    time::Duration,
};

use super::{
    Connection,
    postgres::{Role, Store},
};
use crate::db::pool::{Pool, Session};

/// With the writer and the lookups, the 25 connections a server opens.
pub const READERS: usize = 18;
pub const LOOKUPS: usize = 6;
const LOOKUP_PATIENCE: Duration = Duration::from_secs(2);

impl Session for Connection {
    fn usable(&self) -> bool {
        matches!(self, Self::Pg(db) if db.alive())
    }

    fn settle(&mut self) -> bool {
        self.rollback();
        self.usable()
    }
}

pub fn readers() -> Pool<Connection> {
    sessions(READERS, Role::Reader)
}

/// Sessions of their own, so that uploads do not wait behind pages.
pub fn lookups() -> Pool<Connection> {
    sessions(LOOKUPS, Role::Lookup).patience(LOOKUP_PATIENCE)
}

fn sessions(size: usize, role: Role) -> Pool<Connection> {
    Pool::new(size, move || Ok(Connection::Pg(Store::connect(role)?)))
}

static LEASED: AtomicU64 = AtomicU64::new(0);

/// A ClickHouse client for one user. Every statement is a request of its own, so nobody waits for the
/// insert of another, and the rows a user holds back are its own.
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

impl DerefMut for Lease {
    fn deref_mut(&mut self) -> &mut Connection {
        &mut self.0
    }
}
