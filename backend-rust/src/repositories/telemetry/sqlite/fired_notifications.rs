use crate::db::telemetry::like_pattern;

/// The patterns that find a text whatever its case. SQLite only knows the case of ASCII letters, so
/// other text is also looked for as it was typed.
pub fn patterns(search: &str) -> Vec<String> {
    let typed = like_pattern(search);
    let lower = like_pattern(&search.to_lowercase());
    if search.is_ascii() || lower == typed {
        vec![lower]
    } else {
        vec![lower, typed]
    }
}

/// Matches a column with the parameter at `place`.
pub fn matches(column: &str, place: usize) -> String {
    format!("lower({column}) LIKE ?{place} ESCAPE '\\'")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sqlite_also_looks_for_what_was_typed() {
        assert_eq!(patterns("Api_1"), ["%api\\_1%"]);
        assert_eq!(patterns("Über"), ["%über%", "%Über%"]);
        assert_eq!(patterns("über"), ["%über%"]);
    }
}
