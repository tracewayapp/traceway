//! What the charts of a project are read with.

/// The server a metric point is from, or NULL.
pub const SERVER_NAME: &str = "json_extract_string(tags,'$.server_name')";
