//! Uploads that are being read, whose rows others wait for to be stored together.

use std::{
    cell::RefCell,
    marker::PhantomData,
    sync::{Condvar, Mutex},
};

use crate::unwind::Lock;

static UPCOMING: Mutex<usize> = Mutex::new(0);
static ALL_HERE: Condvar = Condvar::new();

thread_local! {
    static READING: RefCell<Option<Upcoming>> = const { RefCell::new(None) };
}

/// An upload that was received and will have rows to store in a moment.
pub struct Upcoming(());

impl Upcoming {
    pub fn announce() -> Self {
        *UPCOMING.guard() += 1;
        Self(())
    }

    /// From now on it is this thread that reads it.
    pub fn read_here(self) -> Reading {
        READING.set(Some(self));
        Reading(PhantomData)
    }
}

impl Drop for Upcoming {
    fn drop(&mut self) {
        let mut upcoming = UPCOMING.guard();
        *upcoming -= 1;
        if *upcoming == 0 {
            ALL_HERE.notify_all();
        }
    }
}

/// Until it is dropped, the thread may read an upload that others wait for.
pub struct Reading(PhantomData<*const ()>);

impl Drop for Reading {
    fn drop(&mut self) {
        arrived();
    }
}

/// Nobody has to wait any longer for the upload that this thread reads.
pub fn arrived() {
    drop(READING.take());
}

/// ClickHouse stores several groups at a time, and those that come later are just the next.
#[cfg(not(feature = "pgch"))]
pub fn wait_for_upcoming(patience: std::time::Duration) {
    let upcoming = UPCOMING.guard();
    if *upcoming > 0 && !patience.is_zero() {
        drop(ALL_HERE.wait_timeout_while(upcoming, patience, |upcoming| *upcoming > 0));
    }
}
