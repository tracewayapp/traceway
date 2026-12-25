//! Reasons of session recordings, where SQLite and DuckDB agree.

pub const ON_CONFLICT: &str =
    " ON CONFLICT(project_id,trigger_id,session_id,revision) DO UPDATE SET fired_at=
                CASE WHEN excluded.fired_at<session_recording_reasons.fired_at
                THEN excluded.fired_at ELSE session_recording_reasons.fired_at END";
