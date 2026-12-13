mod mobile;
use regex::Regex;
use sha2::{Digest, Sha256};
use std::sync::LazyLock;

// Order and ASCII character classes must stay in sync with ComputeExceptionHash.
static RULES: LazyLock<Vec<(Regex, &str)>> = LazyLock::new(|| {
    [
        (
            r"(?m)^(Caused by:[\t\n\f\r ]*[[a-zA-Z0-9_].$]+):[\t\n\f\r ]*.+",
            "$1",
        ),
        (r"(?m)^(\*?[[a-zA-Z0-9_].]+):[\t\n\f\r ]*.+", "$1"),
        (
            r"(?m)^( {0,4})(.+)\(\)(\n {4}.+:[0-9]+:[0-9]+)$",
            "${1}<fn>${3}",
        ),
        (r"[a-zA-Z][a-zA-Z0-9+.\-]*://[^/[\t\n\f\r ]]*", ""),
        (r"/[^[\t\n\f\r ]:]+/([^/[\t\n\f\r ]:]+:[0-9]+)", "$1"),
        (r"(?m)^([\t\n\f\r ]*.+:(?:[2-9]|[1-9][0-9]+)):[0-9]+$", "$1"),
        (r"@v[[0-9].]+", ""),
        (r"0x[0-9a-fA-F]+", "<hex>"),
        (
            r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
            "<uuid>",
        ),
        (r"(^|[^:[0-9]])([0-9]{5,})($|[^[0-9]])", "${1}<id>${3}"),
        (
            r"[[a-zA-Z0-9_].\-]+@[[a-zA-Z0-9_].\-]+\.[a-zA-Z0-9_]+",
            "<email>",
        ),
        (
            r"[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}(:[0-9]+)?",
            "<ip>",
        ),
        (r"goroutine [0-9]+", "goroutine <n>"),
        (
            r"\(([a-zA-Z0-9_][[a-zA-Z0-9_].$]*\.(?:java|kt|scala)):[0-9]+\)",
            "($1)",
        ),
        (r"\.\.\. [0-9]+ more", "... more"),
        (r"[ \t]+", " "),
        (r"\n+", "\n"),
    ]
    .into_iter()
    .map(|(pattern, replacement)| (Regex::new(pattern).unwrap(), replacement))
    .collect()
});

pub fn hash(stack: &str, message: bool) -> String {
    if !message && let Some(key) = mobile::fingerprint(stack) {
        return hex::encode(&Sha256::digest(key)[..8]);
    }
    let mut normalized = stack.to_owned();
    if !message {
        for (regex, replacement) in RULES.iter() {
            if let std::borrow::Cow::Owned(s) = regex.replace_all(&normalized, *replacement) {
                normalized = s;
            }
        }
    }
    hex::encode(&Sha256::digest(normalized.trim())[..8])
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn javascript_columns() {
        let issue = |n: usize, c: usize| {
            hash(
                &format!("Error: bad {c}\n    /dir{c}/main.js:{n}:{c}"),
                false,
            )
        };
        assert_eq!(issue(42, 1), "404501f0ee340307");
        assert_eq!(issue(42, 1), issue(42, 2));
        assert_ne!(issue(1, 1), issue(1, 2));
    }

    #[test]
    fn messages_keep_ids_and_ignore_surrounding_whitespace() {
        assert_eq!(hash("  Order 10000\n", true), "3c7b263ff177dd3e");
        assert_ne!(hash("Order 10000", true), hash("Order 20000", true));
    }
}
