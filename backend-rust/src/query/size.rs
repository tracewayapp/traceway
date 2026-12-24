//! How big a query may be. Parsing takes time that grows with its length, and evaluating it takes stack that
//! grows with its depth.

use std::sync::LazyLock;

use regex::Regex;

use crate::error::{Result, err};

const MAX_BYTES: usize = 16 << 10;
/// No tree is deeper than the operators and open brackets of the query it was read from.
const MAX_DEPTH: usize = 250;

/// Refuses a query, in any of the query languages, that is too long or too deep.
pub fn check(query: &str) -> Result<()> {
    if query.len() > MAX_BYTES {
        return Err(err(
            400,
            &format!(
                "the query is {} bytes long; a query may be at most {MAX_BYTES}",
                query.len()
            ),
        ));
    }
    if depth(query) > MAX_DEPTH {
        return Err(err(
            400,
            &format!("the query nests more than {MAX_DEPTH} operators and brackets"),
        ));
    }
    Ok(())
}

fn depth(query: &str) -> usize {
    static TOKEN: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(concat!(
            r#""(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'|`[^`]*`|#[^\n]*"#,
            r"|(?P<open>[(\[{])|(?P<close>[)\]}])",
            r"|(?P<operator>&&|\|\||==|[-+*/%^!<>]|(?i:\b(?:and|or|unless|atan2)\b))",
        ))
        .unwrap()
    });
    let (mut operators, mut open, mut deepest) = (0, 0usize, 0);
    for token in TOKEN.captures_iter(query) {
        if token.name("operator").is_some() {
            operators += 1;
        } else if token.name("open").is_some() {
            open += 1;
            deepest = deepest.max(open);
        } else if token.name("close").is_some() {
            open = open.saturating_sub(1);
        }
    }
    operators + deepest
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn depth_counts_operators_and_open_brackets() {
        for (query, want) in [
            ("up", 0),
            (r#"sum(rate(a{b="((--"}[5m])) + 1"#, 4),
            ("a # ((((\n or b", 1),
            ("{ .a = 1 && .b = 2 }", 2),
            ("---1", 3),
        ] {
            assert_eq!(depth(query), want, "{query}");
        }
    }

    #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
    #[test]
    fn a_query_at_the_limit_fits_the_stack_of_a_thread() {
        let db = crate::telemetry::open(":memory:").unwrap();
        let window = crate::query::Window {
            instant: true,
            lookback: 300_000,
            timeout: std::time::Duration::from_secs(30),
            start: 0,
            end: 0,
            step: 1,
        };
        let chain = vec!["1"; MAX_DEPTH + 1];
        for query in [
            chain.join("+"),
            chain.join(" ^ "),
            format!("{}1{}", "(".repeat(MAX_DEPTH), ")".repeat(MAX_DEPTH)),
            format!("{}1", "-".repeat(MAX_DEPTH)),
        ] {
            check(&query).unwrap();
            let none = Default::default();
            crate::query::execute(&db, "", &query, false, &window, &none, &Default::default())
                .unwrap();
            check(&format!("{query}+(1)")).unwrap_err();
        }
        let filters = vec!["a=1"; MAX_DEPTH / 2].join(" or ");
        crate::query::loki::parse_metric(
            &format!(r#"count_over_time({{a="b"}} | {filters} [5m])"#),
            false,
        )
        .unwrap();
        crate::query::trace::parse(&format!("{{ {} }}", vec![".a"; MAX_DEPTH - 1].join(" && ")))
            .unwrap();
    }
}
