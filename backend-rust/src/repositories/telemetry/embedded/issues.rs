/// The groups of occurrences that match ?1 to ?6: project, from, to, search, kind and whether
/// archived ones count, which otherwise return with the first occurrence after their archiving.
pub const GROUPED: &str = "FROM exceptions_v2 e
    WHERE project_id=?1 AND recorded_at BETWEEN ?2 AND ?3
      AND (?4='' OR instr(lower(stack_trace),lower(?4))>0)
      AND (?5 IS NULL OR is_message=?5) GROUP BY exception_hash
    HAVING ?6 OR MAX(recorded_at)>COALESCE((SELECT MAX(a.archived_at) FROM archived_exceptions a
        WHERE a.project_id=?1 AND a.exception_hash=e.exception_hash),'0001-01-01')";
