use std::collections::HashSet;

use crate::db::telemetry::{Connection, Result, params};

/// The groups of occurrences that match ?1 to ?6: project, from, to, search, kind and whether
/// archived ones count, which otherwise return with the first occurrence after their archiving.
pub const GROUPED: &str = "FROM exceptions_v2 e
    WHERE project_id=?1 AND recorded_at BETWEEN ?2 AND ?3
      AND (?4='' OR instr(lower(stack_trace),lower(?4))>0)
      AND (?5 IS NULL OR is_message=?5) GROUP BY exception_hash
    HAVING ?6 OR MAX(recorded_at)>COALESCE((SELECT MAX(a.archived_at) FROM archived_exceptions a
        WHERE a.project_id=?1 AND a.exception_hash=e.exception_hash),'0001-01-01')";

/// The issues that occurred before what `arrived` in this transaction, or if they are `archived` since
/// then. The transaction sees its own rows too, and an issue that occurs all the time has many, so
/// this counts no further than it has to.
pub fn already_known(
    tx: &Connection,
    project: &str,
    arrived: &[(&str, i64)],
    archived: &HashSet<String>,
) -> Result<HashSet<String>> {
    let mut known = HashSet::new();
    for (hash, count) in arrived {
        let since = if archived.contains(*hash) {
            "AND recorded_at>(SELECT max(archived_at) FROM archived_exceptions
                WHERE project_id=?1 AND exception_hash=?2)"
        } else {
            ""
        };
        let sql = format!(
            "SELECT count(*) FROM (SELECT 1 FROM exceptions_v2
                WHERE project_id=?1 AND exception_hash=?2 {since} LIMIT ?3)"
        );
        let mut statement = tx.prepare_cached(&sql)?;
        let found: i64 =
            statement.query_row(params![project, hash, count + 1], |row| row.get(0))?;
        if found > *count {
            known.insert((*hash).to_owned());
        }
    }
    Ok(known)
}
