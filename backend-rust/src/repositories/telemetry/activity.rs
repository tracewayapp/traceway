//! Whether a project reports anything at all.

use chrono::{DateTime, Utc};

use crate::{db::telemetry, error::Result, monitoring, time::stamp};

/// Whether there was a request or an exception in the range.
pub fn any(
    db: &telemetry::Connection,
    project: &str,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
) -> Result<bool> {
    for (table, name) in [
        ("endpoints_v2", "dashboard.count_endpoints"),
        ("exceptions_v2", "dashboard.count_exceptions"),
    ] {
        let _counting = monitoring::span(name);
        let sql = format!(
            "SELECT 1 FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ? LIMIT 1"
        );
        let args = [project.to_owned(), stamp(from), stamp(to)];
        let found = !telemetry::collect(db, &sql, args, |_| Ok(()))?.is_empty();
        monitoring::attr("dashboard.found", &found.to_string());
        if found {
            return Ok(true);
        }
    }
    Ok(false)
}
