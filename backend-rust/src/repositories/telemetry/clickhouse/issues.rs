use std::collections::HashSet;

use crate::db::telemetry::{Connection, Result, params_from_iter};

/// The latest stack trace of a group.
pub const STACK: &str = "argMax(stack_trace,recorded_at)";

/// The groups of occurrences that match ?1 to ?6: project, from, to, search, kind and whether
/// archived ones count, which otherwise return with the first occurrence after their archiving.
pub const GROUPED: &str =
    "FROM exceptions_v2 e LEFT JOIN (SELECT exception_hash,MAX(archived_at) AS cutoff
    FROM archived_exceptions WHERE project_id=?1 GROUP BY exception_hash) a USING (exception_hash)
    WHERE e.project_id=?1 AND e.recorded_at BETWEEN ?2 AND ?3
      AND (?4='' OR position(lower(e.stack_trace),lower(?4))>0)
      AND (?5 IS NULL OR e.is_message=?5) GROUP BY exception_hash
    HAVING ?6 OR MAX(e.recorded_at)>MAX(a.cutoff)";

/// The issues that occurred before what `arrived` in this transaction, or if they are archived since
/// then. The rows of the transaction are sent when it commits, so the query finds none of them.
pub fn already_known(
    tx: &Connection,
    project: &str,
    arrived: &[(&str, i64)],
    _archived: &HashSet<String>,
) -> Result<HashSet<String>> {
    let hashes = arrived.iter().map(|(hash, _)| *hash);
    let marks = vec!["?"; arrived.len()].join(",");
    let sql = format!(
        "SELECT exception_hash FROM exceptions_v2 e
        LEFT JOIN (SELECT exception_hash,MAX(archived_at) AS cutoff FROM archived_exceptions
            WHERE project_id=? AND exception_hash IN ({marks}) GROUP BY exception_hash) a
            USING (exception_hash)
        WHERE e.project_id=? AND exception_hash IN ({marks})
        GROUP BY exception_hash HAVING MAX(e.recorded_at)>MAX(a.cutoff)"
    );
    let half = [project].into_iter().chain(hashes);
    tx.prepare(&sql)?
        .query_map(params_from_iter(half.clone().chain(half)), |row| row.get(0))?
        .collect()
}
