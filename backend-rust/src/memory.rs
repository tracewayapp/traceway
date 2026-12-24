//! What ingest last read about a project, kept for when the main database cannot be read, so that
//! uploads outlive a restart of it. The database is asked every time and the last answer only stands
//! in for a failed read. After one, a single caller a second asks and the others go by the last answer
//! at once, so a database that is stuck and not gone costs one upload a second its wait.

use std::{
    collections::HashMap,
    sync::Mutex,
    time::{Duration, Instant},
};

use crate::{error::Result, unwind::Lock};

const PROJECTS: usize = 20_000;
const RETRY: Duration = Duration::from_secs(1);

pub struct Memory<T> {
    known: Mutex<HashMap<String, T>>,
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
    /// A read that says no (a revoked token, a deleted project) also forgets the last answer.
    pub fn or_last(&self, key: &str, read: impl FnOnce() -> Result<T>) -> Result<T> {
        if self.waiting()
            && let Some(value) = self.known.guard().get(key)
        {
            return Ok(value.clone());
        }
        let result = read();
        *self.failing.guard() =
            matches!(&result, Err(error) if error.is_transient()).then(Instant::now);
        let mut known = self.known.guard();
        match result {
            Ok(value) => {
                if known.len() >= PROJECTS && !known.contains_key(key) {
                    known.clear();
                }
                known.insert(key.to_owned(), value.clone());
                Ok(value)
            }
            Err(error) if error.is_transient() => known.get(key).cloned().ok_or(error),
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::error::err;

    #[test]
    fn the_last_answer_stands_in_for_a_failed_read_only() {
        let memory = Memory::default();
        let down = || Err(err(500, "").retry_after(2));
        assert_eq!(memory.or_last("a", down).unwrap_err().status(), 500);
        assert_eq!(memory.or_last("a", || Ok(1)).unwrap(), 1);
        assert_eq!(memory.or_last("a", down).unwrap(), 1);
        assert_eq!(memory.or_last("b", down).unwrap_err().status(), 500);
        // Nobody asks a database that has just failed about what is known.
        assert_eq!(memory.or_last("a", || unreachable!()).unwrap(), 1);
        std::thread::sleep(RETRY);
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
