//! Names that must differ in more than capitals.

/// Matches `name` in any case.
pub fn same_name(name: &str) -> regex::Regex {
    let pattern = format!(r"\A(?i:{})\z", regex::escape(name));
    regex::Regex::new(&pattern).expect("an escaped name")
}
