//! What ingest last read about a project. For a second it goes by that, unless a project was changed on
//! this server: another one next to it on the same PostgreSQL takes as long to notice. After that the
//! last answer only stands in for a failed read, so that uploads outlive a restart of the main database.
//! After a failure a single caller a second asks and the others go by the last answer at once, so a
//! database that is stuck and not gone costs one upload a second its wait.

use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use crate::{db::peers, error::Result, unwind::Lock};

const PROJECTS: usize = 20_000;
const RETRY: Duration = Duration::from_secs(1);

const HOLDS: Duration = Duration::from_secs(1);
/// The news of a change comes before its commit, which may take a while.
const SETTLES: Duration = Duration::from_secs(10);

pub struct Memory<T> {
    /// With when they were read.
    known: Mutex<HashMap<String, (Instant, T)>>,
    failing: Mutex<Option<Instant>>,
}

impl<T> Default for Memory<T> {
    fn default() -> Self {
        Self {
            known: Mutex::default(),
            failing: Mutex::default(),
        }
    }
}

impl<T: Clone> Memory<T> {
    /// The answer of the last second.
    pub fn recent(&self, key: &str) -> Option<T> {
        if peers::changed_within(SETTLES) {
            return None;
        }
        let known = self.known.guard();
        let recent = known.get(key).filter(|(at, _)| at.elapsed() < HOLDS);
        recent.map(|(_, value)| value.clone())
    }

    /// The answer of the last second, or what `read` says. A read that says no (a revoked token, a
    /// deleted project) also forgets the last answer.
    pub fn or_last(&self, key: &str, read: impl FnOnce() -> Result<T>) -> Result<T> {
        if let Some(value) = self.recent(key) {
            return Ok(value);
        }
        if self.waiting()
            && let Some((_, value)) = self.known.guard().get(key)
        {
            return Ok(value.clone());
        }
        let asked = Instant::now();
        let result = read();
        *self.failing.guard() =
            matches!(&result, Err(error) if error.is_transient()).then(Instant::now);
        let mut known = self.known.guard();
        match result {
            Ok(value) => {
                if known.len() >= PROJECTS && !known.contains_key(key) {
                    known.clear();
                }
                known.insert(key.to_owned(), (asked, value.clone()));
                Ok(value)
            }
            Err(error) if error.is_transient() => {
                let last = known.get(key).map(|(_, value)| value.clone());
                last.ok_or(error)
            }
            Err(error) => {
                known.remove(key);
                Err(error)
            }
        }
    }

    /// Whether a read failed lately and somebody else is finding out if the next one does.
    fn waiting(&self) -> bool {
        let mut failing = self.failing.guard();
        let Some(since) = failing.as_mut() else {
            return false;
        };
        let waiting = since.elapsed() < RETRY;
        if !waiting {
            *since = Instant::now();
        }
        waiting
    }
}

type Slot<T> = Arc<Mutex<Option<(Instant, T)>>>;

/// Answers that take long to find and that many ask for at once. One of them finds an answer while the
/// others wait for it, and it holds for a while.
pub struct Shared<T> {
    holds: Duration,
    known: Mutex<HashMap<String, Slot<T>>>,
}

impl<T: Clone> Shared<T> {
    pub fn new(holds: Duration) -> Self {
        Self {
            holds,
            known: Mutex::default(),
        }
    }

    /// Only what was found is kept, so that asking for what does not exist takes no memory.
    pub fn get(&self, key: &str, find: impl FnOnce() -> Result<T>) -> Result<T> {
        let slot = self.slot(key);
        let mut answer = slot.guard();
        if let Some((_, value)) = answer.as_ref().filter(|(at, _)| self.is_fresh(*at)) {
            return Ok(value.clone());
        }
        let at = Instant::now();
        let found = find();
        match &found {
            Ok(value) => *answer = Some((at, value.clone())),
            Err(_) => self.leave(key, &slot),
        }
        found
    }

    /// Whoever is finding the answer right now may have read what it was before, and keeps it to itself.
    pub fn forget(&self, key: &str) {
        self.known.guard().remove(key);
    }

    fn slot(&self, key: &str) -> Slot<T> {
        let mut known = self.known.guard();
        if !known.contains_key(key) {
            known.retain(|_, slot| {
                let Ok(answer) = slot.try_lock() else {
                    return true;
                };
                answer.as_ref().is_some_and(|(at, _)| self.is_fresh(*at))
            });
        }
        known.entry(key.to_owned()).or_default().clone()
    }

    fn leave(&self, key: &str, slot: &Slot<T>) {
        let mut known = self.known.guard();
        if known.get(key).is_some_and(|kept| Arc::ptr_eq(kept, slot)) {
            known.remove(key);
        }
    }

    fn is_fresh(&self, at: Instant) -> bool {
        at.elapsed() < self.holds
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::error::err;
    use std::{sync::atomic::*, thread};

    #[test]
    fn one_caller_finds_what_many_ask_for() {
        let pages = Shared::new(Duration::from_millis(400));
        let finds = AtomicUsize::new(0);
        let find = || {
            thread::sleep(Duration::from_millis(50));
            Ok(finds.fetch_add(1, Ordering::SeqCst))
        };
        thread::scope(|scope| {
            for _ in 0..8 {
                scope.spawn(|| assert_eq!(pages.get("shop", find).unwrap(), 0));
            }
        });
        pages.forget("shop");
        assert_eq!(pages.get("shop", find).unwrap(), 1);
        thread::sleep(Duration::from_millis(400));
        assert_eq!(pages.get("shop", find).unwrap(), 2);
    }

    #[test]
    fn an_answer_from_before_a_change_is_not_kept() {
        let pages = Shared::new(Duration::from_secs(60));
        let before = pages.get("shop", || {
            pages.forget("shop");
            Ok("before")
        });
        assert_eq!(before.unwrap(), "before");
        assert_eq!(pages.get("shop", || Ok("after")).unwrap(), "after");
    }

    #[test]
    fn what_does_not_exist_or_is_old_takes_no_memory() {
        let pages = Shared::<()>::new(Duration::from_millis(1));
        assert!(pages.get("none", || Err(err(404, ""))).is_err());
        assert!(pages.known.guard().is_empty());
        pages.get("old", || Ok(())).unwrap();
        thread::sleep(Duration::from_millis(5));
        pages.get("new", || Ok(())).unwrap();
        assert_eq!(pages.known.guard().len(), 1);
    }

    #[test]
    fn an_answer_holds_for_a_second_or_until_a_project_changes() {
        let memory = Memory::default();
        assert_eq!(memory.or_last("a", || Ok(1)).unwrap(), 1);
        assert_eq!(memory.or_last("a", || unreachable!()).unwrap(), 1);
        assert_eq!(memory.recent("b"), None);
        thread::sleep(HOLDS);
        assert_eq!(memory.recent("a"), None);
        assert_eq!(memory.or_last("a", || Ok(2)).unwrap(), 2);
    }

    #[test]
    fn the_last_answer_stands_in_for_a_failed_read_only() {
        let memory = Memory::default();
        let down = || Err(err(500, "").retry_after(2));
        assert_eq!(memory.or_last("a", down).unwrap_err().status(), 500);
        assert_eq!(memory.or_last("a", || Ok(1)).unwrap(), 1);
        thread::sleep(HOLDS);
        assert_eq!(memory.or_last("a", down).unwrap(), 1);
        assert_eq!(memory.or_last("b", down).unwrap_err().status(), 500);
        // Nobody asks a database that has just failed about what is known.
        assert_eq!(memory.or_last("a", || unreachable!()).unwrap(), 1);
        thread::sleep(RETRY);
        assert_eq!(
            memory
                .or_last("a", || Err(err(401, "")))
                .unwrap_err()
                .status(),
            401
        );
        assert_eq!(memory.or_last("a", down).unwrap_err().status(), 500);
    }
}
