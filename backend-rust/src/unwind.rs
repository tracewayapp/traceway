//! What outlives a panic: a request or a pass of a worker that fails takes nothing down with it, not a
//! thread or a lock. `db::reset` does the same for transactions.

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

#[cfg(test)]
mod tests {
    use super::*;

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
