//! What ingest last read about a project, kept for when the main database cannot be read. Go holds
//! every project in memory (cache.ProjectCache), so its ingest outlives a restart of the database;
//! here the database is asked every time and the last answer only stands in for a failed read.
use super::*;

const PROJECTS: usize = 20_000;

pub struct Memory<T>(Mutex<HashMap<String, T>>);

impl<T> Default for Memory<T> {
    fn default() -> Self {
        Self(Mutex::default())
    }
}
impl<T: Clone> Memory<T> {
    /// A read that says no (a revoked token, a deleted project) also forgets the last answer.
    pub fn or_last(&self, key: &str, read: impl FnOnce() -> Result<T>) -> Result<T> {
        let result = read();
        let mut known = self.0.guard();
        match result {
            Ok(value) => {
                if known.len() >= PROJECTS && !known.contains_key(key) {
                    known.clear();
                }
                known.insert(key.to_owned(), value.clone());
                Ok(value)
            }
            Err(e) if e.2.is_some() => known.get(key).cloned().ok_or(e),
            Err(e) => {
                known.remove(key);
                Err(e)
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_last_answer_stands_in_for_a_failed_read_only() {
        let memory = Memory::default();
        let down = || Err(Error(500, String::new(), Some(2)));
        assert_eq!(memory.or_last("a", down).unwrap_err().0, 500);
        assert_eq!(memory.or_last("a", || Ok(1)).unwrap(), 1);
        assert_eq!(memory.or_last("a", down).unwrap(), 1);
        assert_eq!(memory.or_last("b", down).unwrap_err().0, 500);
        assert_eq!(
            memory.or_last("a", || Err(err(401, ""))).unwrap_err().0,
            401
        );
        assert_eq!(memory.or_last("a", down).unwrap_err().0, 500);
    }
}
