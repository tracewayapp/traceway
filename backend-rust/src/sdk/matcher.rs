//! The matcher of a trigger's step, which a client tests against each record it makes.

use std::sync::LazyLock;

use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::conditions::check_test;
use crate::json::or_default;

const MAX_DEPTH: usize = 8;
const MAX_MATCHERS: usize = 50;

type Check = Result<(), String>;

/// Exactly one of an event, a condition (key, op) and a combination of matchers.
#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct Matcher {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub event: Option<Event>,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub key: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub op: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub value: Option<Value>,
    #[serde(deserialize_with = "or_default", skip_serializing_if = "Vec::is_empty")]
    pub values: Vec<Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub all: Option<Vec<Matcher>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub any: Option<Vec<Matcher>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub not: Option<Box<Matcher>>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct Event {
    #[serde(rename = "type")]
    pub kind: String,
    pub value: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    mode: String,
}

impl Matcher {
    pub fn check(&self) -> Check {
        self.check_within(0, &mut 0)
    }

    fn check_within(&self, depth: usize, seen: &mut usize) -> Check {
        *seen += 1;
        if depth > MAX_DEPTH || *seen > MAX_MATCHERS {
            return Err("matcher is nested too deeply or has too many conditions".into());
        }
        let forms = [
            self.event.is_some(),
            !self.key.is_empty() || !self.op.is_empty(),
            self.all.is_some(),
            self.any.is_some(),
            self.not.is_some(),
        ];
        let lists = [&self.all, &self.any];
        if lists.into_iter().flatten().any(Vec::is_empty) {
            return Err("all and any need at least one matcher".into());
        }
        if forms.into_iter().filter(|given| *given).count() != 1 {
            return Err(
                "a matcher is a condition (key, op) or exactly one of all, any, not".into(),
            );
        }
        let nested = lists.into_iter().flatten().flatten();
        for matcher in nested.chain(self.not.as_deref()) {
            matcher.check_within(depth + 1, seen)?;
        }
        if let Some(event) = &self.event {
            return event.check();
        }
        if self.key.is_empty() && self.op.is_empty() {
            return Ok(());
        }
        if self.key.is_empty() {
            return Err("a condition needs a key".into());
        }
        check_test(&self.key, &self.op, self.value.as_ref(), &self.values)
    }
}

impl Event {
    fn check(&self) -> Check {
        let value = self.value.as_str();
        if value.trim().is_empty() || value.len() > 256 {
            return Err("event value must be 1-256 characters".into());
        }
        if !matches!(self.mode.as_str(), "" | "exact" | "contains") {
            return Err("event mode must be exact or contains".into());
        }
        match self.kind.as_str() {
            "click" | "hover" => check_selector(value),
            "navigation" => check_route(value),
            "log" => Ok(()),
            _ => Err("event type must be click, hover, navigation or log".into()),
        }
    }
}

static SELECTOR: LazyLock<Regex> = LazyLock::new(|| {
    let space = r"[\t\n\f\r ]";
    let ident = r"(?:-?[A-Za-z_]|--)[A-Za-z0-9_-]*";
    let atom =
        format!(r#"(?:[.#]{ident}|\[{ident}(?:[~|^$*]?=(?:"[^"\r\n]*"|'[^'\r\n]*'|{ident}))?\])"#);
    let compound = format!(r"(?:(?:[A-Za-z][A-Za-z0-9_-]*|\*){atom}*|{atom}+)");
    let combinator = format!("(?:{space}*[>+~]{space}*|{space}+)");
    let pattern = format!(r"^{space}*{compound}(?:{combinator}{compound})*{space}*$");
    Regex::new(&pattern).expect("the selector pattern")
});

fn check_selector(selector: &str) -> Check {
    if selector.contains([':', ',', '\\']) || !SELECTOR.is_match(selector) {
        return Err("selectors support tags, ids, classes, attributes and combinators, without pseudo-classes or selector lists; quote an attribute value that is not a name, e.g. [data-step=\"2\"]".into());
    }
    Ok(())
}

fn check_route(route: &str) -> Check {
    if !route.starts_with('/') || route.contains(['?', '#', '*']) {
        return Err("navigation uses a pathname with optional {parameter} segments".into());
    }
    for segment in route.split('/').filter(|s| s.contains(['{', '}'])) {
        let name = segment
            .strip_prefix('{')
            .and_then(|segment| segment.strip_suffix('}'))
            .unwrap_or_default();
        let named = name.starts_with(|c: char| c.is_ascii_alphabetic() || c == '_')
            && name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_');
        if !named {
            return Err("invalid route parameter".into());
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    fn accepts(matcher: Value) -> bool {
        serde_json::from_value::<Matcher>(matcher).is_ok_and(|matcher| matcher.check().is_ok())
    }

    #[test]
    fn a_matcher_is_one_thing() {
        let condition = json!({"key": "signal", "op": "eq", "value": "console"});
        assert!(accepts(condition.clone()));
        assert!(accepts(json!({"not": condition})));
        assert!(accepts(
            json!({"any": [condition, {"key": "a", "op": "exists"}]})
        ));
        assert!(!accepts(json!({})));
        assert!(!accepts(json!({"all": []})));
        assert!(!accepts(json!({"all": [null]})));
        assert!(!accepts(json!({"op": "exists"})));
        assert!(!accepts(
            json!({"key": "a", "op": "exists", "not": condition})
        ));
        let nested = |depth| (0..depth).fold(condition.clone(), |inner, _| json!({"not": inner}));
        assert!(accepts(nested(MAX_DEPTH)));
        assert!(!accepts(nested(MAX_DEPTH + 1)));
        assert!(!accepts(json!({"all": vec![condition; MAX_MATCHERS]})));
    }

    #[test]
    fn events_name_what_a_client_can_match() {
        let event = |kind, value| accepts(json!({"event": {"type": kind, "value": value}}));
        for selector in [
            "button.pay",
            "#a > [data-step=\"2\"]",
            "*[data-x]",
            "a b + c",
        ] {
            assert!(event("click", selector), "{selector}");
        }
        for selector in ["a:hover", "a, b", "[data-step=2]", " ", "> a"] {
            assert!(!event("hover", selector), "{selector}");
        }
        for route in ["/", "/users/{id}/edit"] {
            assert!(event("navigation", route), "{route}");
        }
        for route in ["users", "/a?b", "/{1}", "/x{id}", "/{}"] {
            assert!(!event("navigation", route), "{route}");
        }
        assert!(event("log", "anything: at all"));
        assert!(!event("scroll", "x"));
    }
}
