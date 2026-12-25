pub use crate::repositories::telemetry::embedded::sessions::{
    MATCHES, SETTINGS, TABLE, VERSION, held, recorded_ends, session_of,
};

/// The time of a recording `r`, the last one within a session `o`, and the milliseconds that
/// `Session::settle` arrives at for the session `s` with the recordings `a`.
pub fn length(max: i64, idle: i64, cap: i64) -> (&'static str, String, String) {
    let at = "coalesce(r.ended_at,r.recorded_at)";
    let inside = format!(
        "max(CASE WHEN julianday({at})<=julianday(o.started_at)+{max}/1440.0 THEN {at} END)"
    );
    let last = format!(
        "max(CASE WHEN julianday(a.last_activity)>julianday(s.started_at)+{max}/1440.0 THEN coalesce(a.span_activity,s.started_at)
         ELSE a.last_activity END,s.started_at)"
    );
    let length = format!(
        "CASE WHEN a.last_activity IS NULL THEN min(s.duration/1000000,{cap})
         ELSE min(CAST(round((julianday(CASE WHEN s.ended_at>{last} AND julianday(s.ended_at)<julianday({last})+{idle}/1440.0
         THEN s.ended_at ELSE {last} END)-julianday(s.started_at))*86400000) AS INTEGER),{cap}) END"
    );
    (at, inside, length)
}
