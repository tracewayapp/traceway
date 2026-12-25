//! The statements a session has run lately. PostgreSQL plans one that is sent as text on every run,
//! which takes longer than running most of ours, so those that come back are prepared.

use std::sync::Arc;

use hashlink::LruCache;

use crate::db::remote::placeholders;

/// How many a session keeps. Each takes up to 60 KiB of the server's memory for its plan.
const CAPACITY: usize = 100;

#[derive(Clone)]
pub struct Statement {
    /// With the placeholders of PostgreSQL.
    pub text: Arc<str>,
    /// What the session calls it, once it is prepared.
    pub name: Option<Arc<str>>,
}

pub struct Statements {
    known: LruCache<String, Statement>,
    named: u64,
}

impl Default for Statements {
    fn default() -> Self {
        Self {
            known: LruCache::new(CAPACITY),
            named: 0,
        }
    }
}

impl Statements {
    /// The statement, and whether it ran before.
    pub fn find(&mut self, sql: &str) -> (Statement, bool) {
        if let Some(statement) = self.known.get(sql) {
            return (statement.clone(), true);
        }
        let text = placeholders::replace(sql, |position, _| format!("${position}"));
        let statement = Statement {
            text: text.into(),
            name: None,
        };
        (statement, false)
    }

    /// Keeps a statement that ran. Returns the name of a prepared one that had to go for it.
    pub fn keep(&mut self, sql: &str, statement: Statement) -> Option<Arc<str>> {
        let is_full = self.known.len() == CAPACITY && !self.known.contains_key(sql);
        let gone = is_full.then(|| self.known.remove_lru()).flatten();
        self.known.insert(sql.into(), statement);
        gone?.1.name
    }

    /// Never the same twice, as the server may still know a statement forgotten here.
    pub fn new_name(&mut self) -> Arc<str> {
        self.named += 1;
        format!("s{}", self.named).into()
    }

    pub fn forget(&mut self, sql: &str) {
        self.known.remove(sql);
    }

    /// For a new session, which has none.
    pub fn clear(&mut self) {
        self.known.clear();
    }
}

/// Whether the columns of the result are those of a table, which a migration by another server changes.
pub fn reads_whole_rows(sql: &str) -> bool {
    ["SELECT *", "RETURNING *", ".*"]
        .iter()
        .any(|all| sql.contains(all))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_least_used_statement_goes() {
        let mut statements = Statements::default();
        for i in 0..CAPACITY {
            let sql = format!("SELECT {i}, ?");
            let (mut statement, ran) = statements.find(&sql);
            assert_eq!(
                (ran, &*statement.text),
                (false, &*format!("SELECT {i}, $1"))
            );
            statement.name = Some(statements.new_name());
            assert_eq!(statements.keep(&sql, statement), None);
        }
        assert!(statements.find("SELECT 0, ?").1);
        let (new, _) = statements.find("SELECT 'new'");
        assert_eq!(statements.keep("SELECT 'new'", new).as_deref(), Some("s2"));
        assert!(!statements.find("SELECT 1, ?").1);
        assert!(statements.find("SELECT 0, ?").1);
        statements.clear();
        assert!(!statements.find("SELECT 0, ?").1);
        assert_eq!(&*statements.new_name(), "s101");
    }

    #[test]
    fn whole_rows_are_told_from_counts() {
        for sql in [
            "SELECT * FROM a",
            "SELECT p.*,m.role FROM p",
            "INSERT INTO a RETURNING *",
        ] {
            assert!(reads_whole_rows(sql), "{sql}");
        }
        assert!(!reads_whole_rows("SELECT count(*),2*3 FROM a"));
    }
}
