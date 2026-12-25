pub mod batch;
pub mod graph;
pub mod legacy;
pub mod otlp;
pub mod parse;
pub mod pprof;
pub mod series;

/// Whether the original upload of a pprof profile is kept beside its rows.
pub fn archives() -> bool {
    crate::config::flag("PROFILE_ARCHIVE_RAW").unwrap_or_default()
}
