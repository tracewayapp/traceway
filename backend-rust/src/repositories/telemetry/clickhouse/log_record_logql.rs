/// The nanoseconds a stored time is exact to.
pub const PRECISION: i64 = 1;

/// How long the text of a record is.
pub const BYTES: &str = "length(body)";

/// The number of the bucket a record is in.
pub fn bucket(origin: i64, width: i64) -> String {
    format!("intDiv(toUnixTimestamp64Nano(timestamp)-({origin})+{width}-1,{width})")
}

/// The number of a level as text.
pub fn level_text(level: &str) -> String {
    format!("toString({level})")
}

/// The first non-empty attribute with the key.
pub fn attribute(key: &str) -> String {
    format!(
        "multiIf(resource_attributes['{key}']!='',resource_attributes['{key}'],log_attributes['{key}']!='',log_attributes['{key}'],scope_attributes['{key}'])"
    )
}
