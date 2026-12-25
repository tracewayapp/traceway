//! Grafana's dashboard variables, which Traceway does not have: queries keep the saved selection.

use std::{collections::HashMap, sync::LazyLock};

use regex::Regex;
use serde_json::{Value, json};

use super::{MAX_QUERY, text};

static VARIABLE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"\$\{?[A-Za-z_]\w*|\[\[[A-Za-z_]\w*(?::[^\]]+)?\]\]").expect("a valid pattern")
});
static REFERENCE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^(?:\$(\w+)|\$\{(\w+)(?::regex)?\}|\[\[(\w+)(?::regex)?\]\])$")
        .expect("a valid pattern")
});

/// The variables that dashboards of Traceway have too.
const SHARED: [&str; 8] = [
    "__interval",
    "__interval_ms",
    "__rate_interval",
    "__rate_interval_ms",
    "__range",
    "__range_ms",
    "__range_s",
    "__auto",
];

/// A string literal of PromQL, LogQL and TraceQL, which all read JSON's escapes.
fn quoted(text: &str) -> String {
    json!(text).to_string()
}

/// Leaves `-` alone, unlike `regex::escape`: people read these queries, and it is in most names.
fn escaped(text: &str) -> String {
    let escape = |c| r"\.+*?()|[]{}^$".contains(c).then_some('\\');
    text.chars()
        .flat_map(|c| escape(c).into_iter().chain([c]))
        .collect()
}

pub fn uses_variable(text: &str) -> bool {
    VARIABLE.is_match(text)
}

/// The variable that `text` is nothing but a reference to, or an empty string.
fn referenced(text: &str) -> &str {
    REFERENCE
        .captures(text)
        .and_then(|found| found.iter().skip(1).flatten().next())
        .map_or("", |name| name.as_str())
}

/// The value a variable had when the dashboard was exported, as string literals.
pub struct Selection {
    /// When it is only one.
    pub exact: Option<String>,
    pub pattern: String,
}

impl Selection {
    fn read(variable: &Value) -> Option<Self> {
        let values: Vec<&str> = match &variable["current"]["value"] {
            Value::String(value) => vec![value],
            Value::Array(values) => values.iter().map(Value::as_str).collect::<Option<_>>()?,
            _ => return None,
        };
        let is_open = |value: &&str| value.is_empty() || *value == "$__all" || uses_variable(value);
        if values.is_empty() || values.iter().any(is_open) {
            return None;
        }
        let patterns: Vec<_> = values.iter().map(|value| escaped(value)).collect();
        Some(Self {
            exact: match values.as_slice() {
                [value] => Some(quoted(value)),
                _ => None,
            },
            pattern: quoted(&patterns.join("|")),
        })
    }
}

/// A query after its variables are gone.
#[derive(Default)]
pub struct Rewritten {
    pub query: String,
    /// The matchers that were left out.
    pub dropped: Vec<String>,
    /// The matchers that hold the saved selection now.
    pub pinned: Vec<String>,
}

#[derive(Default)]
pub struct Variables {
    /// The plugin each data source variable or input stands for.
    sources: HashMap<String, String>,
    selections: HashMap<String, Selection>,
}

impl Variables {
    pub fn new(dashboard: &Value) -> Self {
        let mut variables = Self::default();
        for input in dashboard["__inputs"].as_array().into_iter().flatten() {
            if text(input, "type") == "datasource" {
                let plugin = text(input, "pluginId").to_owned();
                variables.sources.insert(text(input, "name").into(), plugin);
            }
        }
        let list = dashboard["templating"]["list"].as_array();
        for variable in list.into_iter().flatten() {
            let name = text(variable, "name");
            if text(variable, "type") == "datasource" {
                if let Some(plugin) = variable["query"].as_str() {
                    variables.sources.insert(name.into(), plugin.into());
                }
            } else if !name.is_empty()
                && !name.starts_with("__")
                && let Some(selection) = Selection::read(variable)
            {
                variables.selections.insert(name.into(), selection);
            }
        }
        variables
    }

    /// The kind of data source a query goes to. In a mixed panel each query names its own, and an
    /// export may name an input or a variable instead of a plugin.
    pub fn data_source(&self, target: &Value, panel: &Value) -> String {
        for source in [&target["datasource"], &panel["datasource"]] {
            let (kind, uid) = match source {
                Value::String(uid) => ("", uid.as_str()),
                Value::Object(_) => (text(source, "type"), text(source, "uid")),
                _ => ("", ""),
            };
            if !kind.is_empty() {
                return kind.to_lowercase();
            }
            let plugin = self.sources.get(referenced(uid));
            if let Some(plugin) = plugin.filter(|plugin| !plugin.is_empty()) {
                return plugin.to_lowercase();
            }
            let uid = uid.to_lowercase();
            if matches!(uid.as_str(), "loki" | "prometheus" | "tempo") {
                return uid;
            }
        }
        String::new()
    }

    /// The literal to put after `prefix`, a matcher up to its operand, for a reference to a
    /// variable.
    pub fn selected(&self, prefix: &str, reference: &str) -> Option<&str> {
        let selection = self.selections.get(referenced(reference))?;
        if prefix.ends_with("=~") || prefix.ends_with("!~") {
            Some(&selection.pattern)
        } else if prefix.ends_with('=') {
            selection.exact.as_deref()
        } else {
            None
        }
    }

    /// Only a whole operand is replaced: variables elsewhere can be part of a template, a regex
    /// or one of Grafana's macros.
    fn bind(&self, matcher: &str) -> Option<String> {
        let at = matcher.find(['"', '`', '\''])?;
        let reference = unquoted(&matcher[at..])?;
        let prefix = matcher[..at].trim();
        let selected = self.selected(prefix, reference)?;
        Some(format!("{prefix}{selected}"))
    }

    /// Takes the variables out of every selector of a query, or returns none when it gets too long.
    pub fn rewrite(&self, query: &str) -> Option<Rewritten> {
        let mut out = Rewritten::default();
        let mut rest = query;
        while let Some(first) = rest.chars().next() {
            let taken = match first {
                '"' | '\'' | '`' => literal(rest).len(),
                '$' if rest[1..].starts_with('{') => rest.find('}').map_or(rest.len(), |at| at + 1),
                '{' => match selector(rest) {
                    Some(body) => {
                        self.rewrite_selector(body, &mut out)?;
                        rest = &rest[body.len() + 2..];
                        continue;
                    }
                    None => rest.len(),
                },
                other => other.len_utf8(),
            };
            out.query += &rest[..taken];
            rest = &rest[taken..];
            if out.query.len() > MAX_QUERY {
                return None;
            }
        }
        Some(out)
    }

    fn rewrite_selector(&self, body: &str, out: &mut Rewritten) -> Option<()> {
        let mut kept = vec![];
        let mut unchanged = true;
        let mut size = 0;
        for matcher in matchers(body) {
            if !filters_by_variable(matcher) {
                kept.push(matcher.to_owned());
                continue;
            }
            unchanged = false;
            match self.bind(matcher) {
                Some(bound) => {
                    size += bound.len();
                    if size > MAX_QUERY {
                        return None;
                    }
                    kept.push(bound);
                    out.pinned.push(matcher.to_owned());
                }
                None => out.dropped.push(matcher.to_owned()),
            }
        }
        out.query += &if unchanged {
            format!("{{{body}}}")
        } else {
            format!("{{{}}}", kept.join(", "))
        };
        Some(())
    }
}

/// The string literal that `text` starts with, up to the end when it is not closed. Between
/// backquotes nothing is escaped.
pub fn literal(text: &str) -> &str {
    let mut chars = text.char_indices();
    let quote = chars.next().map(|(_, quote)| quote);
    while let Some((at, c)) = chars.next() {
        if c == '\\' && quote != Some('`') {
            chars.next();
        } else if Some(c) == quote {
            return &text[..at + 1];
        }
    }
    text
}

/// What a literal holds, when all of `text` is one.
pub fn unquoted(text: &str) -> Option<&str> {
    let quote = text.chars().next()?;
    let whole = literal(text).len() == text.len() && text.len() > 1;
    text[1..].strip_suffix(quote).filter(|_| whole)
}

/// What is between the braces that `text` starts with, if they are closed.
fn selector(text: &str) -> Option<&str> {
    let mut at = 1;
    while let Some(c) = text[at..].chars().next() {
        at += match c {
            '"' | '\'' | '`' => literal(&text[at..]).len(),
            '}' => return Some(&text[1..at]),
            other => other.len_utf8(),
        };
    }
    None
}

fn matchers(selector: &str) -> Vec<&str> {
    let mut found = vec![];
    let (mut start, mut at) = (0, 0);
    while let Some(c) = selector[at..].chars().next() {
        if c == ',' {
            found.push(&selector[start..at]);
            start = at + 1;
        }
        at += match c {
            '"' | '\'' | '`' => literal(&selector[at..]).len(),
            other => other.len_utf8(),
        };
    }
    found.push(&selector[start..]);
    found.retain_mut(|matcher| {
        *matcher = matcher.trim();
        !matcher.is_empty()
    });
    found
}

/// Whether a matcher's operand uses a variable that Traceway does not have.
fn filters_by_variable(matcher: &str) -> bool {
    let name = match matcher.chars().next() {
        Some('"' | '\'' | '`') => literal(matcher).len(),
        _ => 0,
    };
    let Some(operand) = matcher[name..].find(['"', '\'', '`']) else {
        return false;
    };
    VARIABLE
        .find_iter(literal(&matcher[name + operand..]))
        .any(|used| !SHARED.contains(&used.as_str().trim_start_matches(['$', '{'])))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matchers_keep_the_saved_selection() {
        let variables = Variables::new(&json!({"templating": {"list": [
            {"type": "query", "name": "svc", "current": {"value": "check-out"}},
            {"type": "query", "name": "env", "current": {"value": ["a.b", "c"]}},
            {"type": "query", "name": "all", "current": {"value": "$__all"}},
        ]}}));
        let rewrite = |query| variables.rewrite(query).unwrap();
        let some = rewrite(r#"up{service="$svc", env=~"${env}", zone="$all", job="api"}"#);
        assert_eq!(
            some.query,
            r#"up{service="check-out", env=~"a\\.b|c", job="api"}"#
        );
        assert_eq!(some.dropped, [r#"zone="$all""#]);
        assert_eq!(some.pinned, [r#"service="$svc""#, r#"env=~"${env}""#]);
        let several = rewrite(r#"up{env="$env"}"#);
        assert_eq!(several.query, "up{}");
        assert_eq!((several.dropped.len(), several.pinned.len()), (1, 0));
        for same in [
            r#"rate(up{job="api"}[$__interval])"#,
            r#"sum(up{a="é,}", b='x'}) + "{" + ${__range}"#,
            r#"label_replace(up{a="b""#,
            r#"up{a=~"$__auto"}"#,
        ] {
            assert_eq!(rewrite(same).query, same);
        }
        assert!(variables.rewrite(&"x".repeat(MAX_QUERY + 1)).is_none());
    }

    #[test]
    fn a_query_names_its_data_source_before_its_panel_does() {
        let variables = Variables::new(&json!({
            "__inputs": [{"type": "datasource", "name": "DS_LOG", "pluginId": "loki"}],
            "templating": {"list": [
                {"type": "datasource", "name": "prom", "query": "prometheus"},
            ]},
        }));
        let mixed = json!({"datasource": {"type": "mixed"}});
        let source = |target, panel: &Value| variables.data_source(&target, panel);
        assert_eq!(source(json!({"datasource": "${DS_LOG}"}), &mixed), "loki");
        let target = json!({"datasource": {"uid": "$prom"}});
        assert_eq!(source(target, &mixed), "prometheus");
        assert_eq!(source(json!({}), &json!({"datasource": "Loki"})), "loki");
        assert_eq!(source(json!({}), &mixed), "mixed");
    }

    #[test]
    fn literals_end_at_their_own_quote() {
        assert_eq!(literal(r#""a\"b"c"#), r#""a\"b""#);
        assert_eq!(literal(r"`a\`b"), r"`a\`");
        assert_eq!(literal("'open"), "'open");
        assert_eq!(unquoted(r#""a""#), Some("a"));
        assert_eq!(unquoted(r#""a"b"#), None);
        assert_eq!(unquoted(r#"""#), None);
    }
}
