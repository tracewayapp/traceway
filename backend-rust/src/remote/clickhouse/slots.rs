//! How many statements run at once. An HTTP client opens as many connections as it is asked for, so what
//! is in flight is counted here.

use std::{
    cell::Cell,
    marker::PhantomData,
    sync::{Condvar, Mutex, OnceLock, PoisonError},
    time::Duration,
};

use crate::{environment, ext, unwind::Lock};

const CONNECTIONS: usize = 64;

/// Whether inserts are collected on the server, which an embedding application may turn on.
pub fn async_insert() -> bool {
    static ON: OnceLock<bool> = OnceLock::new();
    *ON.get_or_init(|| {
        environment::flag("CH_ASYNC_INSERT")
            .or_else(|| environment::flag("CH_ASYNC_INSERT_DEFAULT"))
            .or_else(ext::async_insert_default)
            .unwrap_or_default()
    })
}

pub struct Slots {
    size: usize,
    used: Mutex<usize>,
    freed: Condvar,
}

thread_local! {
    /// The results this thread is still reading. ClickHouse has finished those statements
    /// (`wait_end_of_query`), so a thread runs one at a time and one slot is enough for it. Waiting for a
    /// second while holding the first, enough threads would wait for each other.
    static READING: Cell<usize> = const { Cell::new(0) };
}

impl Slots {
    /// How long a statement waits for its turn.
    pub const PATIENCE: Duration = Duration::from_secs(10);

    fn new(size: usize) -> Self {
        Self {
            size,
            used: Mutex::default(),
            freed: Condvar::new(),
        }
    }

    pub fn shared() -> &'static Self {
        static SLOTS: OnceLock<Slots> = OnceLock::new();
        SLOTS.get_or_init(|| {
            // Inserts that wait for the server's flush hold their connection.
            let waiting = async_insert().then(ext::async_insert_connections).flatten();
            Self::new(waiting.unwrap_or_default().max(CONNECTIONS))
        })
    }

    pub fn acquire(&'static self, patience: Duration) -> Option<Slot> {
        if READING.get() == 0 {
            self.wait(patience)?;
        }
        READING.set(READING.get() + 1);
        Some(Slot(self, PhantomData))
    }

    fn wait(&self, patience: Duration) -> Option<()> {
        let (mut used, waited) = self
            .freed
            .wait_timeout_while(self.used.guard(), patience, |used| *used >= self.size)
            .unwrap_or_else(PoisonError::into_inner);
        if waited.timed_out() {
            return None;
        }
        *used += 1;
        Some(())
    }
}

/// Stays on the thread that took it.
pub struct Slot(&'static Slots, PhantomData<*const ()>);

impl Drop for Slot {
    fn drop(&mut self) {
        READING.set(READING.get() - 1);
        if READING.get() == 0 {
            *self.0.used.guard() -= 1;
            self.0.freed.notify_one();
        }
    }
}

#[cfg(test)]
mod tests {
    use std::thread;

    use super::*;

    #[test]
    fn a_read_inside_a_read_waits_for_nobody() {
        let slots: &'static Slots = Box::leak(Box::new(Slots::new(1)));
        let outer = slots.acquire(Duration::ZERO).unwrap();
        let inner = slots.acquire(Duration::ZERO).unwrap();
        drop(outer);
        let elsewhere = || {
            let other = thread::spawn(|| slots.acquire(Duration::ZERO).is_some());
            other.join().unwrap()
        };
        assert!(!elsewhere());
        drop(inner);
        assert!(elsewhere());
    }
}
