use crate::repositories::telemetry::store::log_record_logql::EXTRACT;

/// The number of a level as text.
pub fn level_text(level: &str) -> String {
    format!("CAST({level} AS VARCHAR)")
}

/// The first non-empty attribute with the key.
pub fn attribute(key: &str) -> String {
    let read = |column| format!("NULLIF({EXTRACT}({column}_attributes,'$.\"{key}\"'),'')");
    format!(
        "COALESCE({},{},{},'')",
        read("resource"),
        read("log"),
        read("scope")
    )
}
