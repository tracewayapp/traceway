pub use crate::repositories::telemetry::embedded::sessions::{
    MATCHES, SETTINGS, TABLE, VERSION, held, recorded_ends, session_of,
};

/// The time of a recording `r`, the last one within a session `o`, and the milliseconds that
/// `Session::settle` arrives at for the session `s` with the recordings `a`.
pub fn length(max: i64, idle: i64, cap: i64) -> (&'static str, String, String) {
    let at = "coalesce(r.ended_at,r.recorded_at)";
    let inside = format!("max(CASE WHEN {at}<=o.started_at+INTERVAL {max} MINUTE THEN {at} END)");
    let last = format!(
        "greatest(CASE WHEN a.last_activity>s.started_at+INTERVAL {max} MINUTE THEN coalesce(a.span_activity,s.started_at)
         ELSE a.last_activity END,s.started_at)"
    );
    let length = format!(
        "CASE WHEN a.last_activity IS NULL THEN least(CAST(s.duration//1000000 AS BIGINT),{cap})
         ELSE least(epoch_ms(CASE WHEN s.ended_at>{last} AND s.ended_at<{last}+INTERVAL {idle} MINUTE
         THEN s.ended_at ELSE {last} END)-epoch_ms(s.started_at),{cap}) END"
    );
    (at, inside, length)
}
