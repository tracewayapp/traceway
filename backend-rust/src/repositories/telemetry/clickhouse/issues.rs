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
