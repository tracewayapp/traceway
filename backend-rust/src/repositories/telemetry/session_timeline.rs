//! What the logs and spans that carry the id of a session tell about it.

use super::{attributes::text, spans, store::sessions::session_of};
use crate::{
    db::telemetry,
    error::Result,
    models::session_timeline::{Action, Attributes, Kind, Record},
};

/// Log records and spans that are read of each.
pub const LIMIT: usize = 2000;

/// Events the SDK sends for its own sake or as measurements.
const SKIPPED: &str = "'session.start','session.end','traceway.session.update','traceway.trigger.fired',\
'traceway.capture.started','traceway.config.applied','traceway.collection.health','browser.web_vital',\
'browser.resource_timing','browser.navigation_timing','browser.long_task','browser.route_timing'";

/// The log records of a session, without `SKIPPED`: `args` are the project, the window and the
/// session.
pub fn records(db: &telemetry::Connection, args: [&String; 4], order: &str) -> Result<Vec<Record>> {
    let sql = format!(
        "SELECT timestamp,log_attributes,severity_number,body FROM log_records
        WHERE project_id=? AND timestamp BETWEEN ? AND ? AND {}=? AND coalesce({},'') NOT IN ({SKIPPED})
        ORDER BY timestamp {order} LIMIT {LIMIT}",
        session_of("log_attributes"),
        text("log_attributes", "event.name")
    );
    telemetry::collect(db, &sql, args, |row| {
        Ok(Record {
            at: telemetry::time(row.get(0)?)?,
            attributes: Attributes(row.get(1)?),
            severity: row.get(2)?,
            body: row.get(3)?,
        })
    })
}

/// The requests the client sent.
pub fn requests(
    db: &telemetry::Connection,
    args: [&String; 4],
    order: &str,
) -> Result<Vec<Action>> {
    let sql = format!(
        "SELECT start_time_unix_nano,span_attributes,trace_id,span_id,name,duration,status_code FROM spans_v2
        WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND span_kind=3 AND {}=?
        ORDER BY {} {order} LIMIT {LIMIT}",
        session_of("span_attributes"),
        spans::START
    );
    telemetry::collect(db, &sql, args, |row| {
        let attributes = Attributes(row.get(1)?);
        let status_code = attributes.text("http.response.status_code").parse().ok();
        let method = match attributes.get("http.request.method") {
            Some(method) => method,
            None => row.get(4)?,
        };
        let mut error = attributes.get("error.type");
        if error.is_none() && status_code.is_none() && row.get::<_, i64>(6)? == 2 {
            error = Some("failed".to_owned());
        }
        Ok(Action {
            timestamp: spans::started(row, "start_time_unix_nano")?,
            kind: Kind::Network {
                method,
                url: attributes.get("url.full"),
                duration_ms: row.get::<_, i64>(5)? / 1_000_000,
                status_code,
                error,
                trace_id: row.get(2)?,
                span_id: row.get(3)?,
            },
        })
    })
}
