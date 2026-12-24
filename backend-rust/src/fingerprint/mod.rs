//! The hash that groups exceptions into issues.

mod process;

use std::{borrow::Cow, sync::LazyLock};

use regex::Regex;
use sha2::{Digest, Sha256};

/// What differs between two occurrences of one problem, and what it is replaced by. Stored issues
/// keep their hash only while the rules, their order and their ASCII classes stay as they are.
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

/// The issue `stack` belongs to. A message is grouped by its exact text.
pub fn hash(stack: &str, is_message: bool) -> String {
    if is_message {
        return digest(stack.trim());
    }
    if let Some(key) = process::fingerprint(stack) {
        return digest(&key);
    }
    let mut normalized = stack.to_owned();
    for (pattern, replacement) in RULES.iter() {
        if let Cow::Owned(replaced) = pattern.replace_all(&normalized, *replacement) {
            normalized = replaced;
        }
    }
    digest(normalized.trim())
}

fn digest(text: &str) -> String {
    hex::encode(&Sha256::digest(text)[..8])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn columns_count_only_in_minified_files() {
        let issue = |line: usize, column: usize| {
            let stack = format!("Error: bad {column}\n    /dir{column}/main.js:{line}:{column}");
            hash(&stack, false)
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
