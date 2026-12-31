//! Which clients a rule or capture is for.

use std::{cmp::Ordering, collections::HashMap};

use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use uuid::Uuid;

use crate::{
    error::{Result, internal, validation},
    json::{canonical, or_default},
};

const OPS: [&str; 15] = [
    "eq",
    "neq",
    "in",
    "not_in",
    "contains",
    "icontains",
    "starts_with",
    "glob",
    "exists",
    "not_exists",
    "gt",
    "gte",
    "lt",
    "lte",
    "version",
];

type Check = std::result::Result<(), String>;

/// Every condition holds, and the client is in the part the rule is rolled out to.
#[derive(Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct Conditions {
    #[serde(deserialize_with = "or_default", skip_serializing_if = "Vec::is_empty")]
    all: Vec<Condition>,
    #[serde(skip_serializing_if = "Option::is_none")]
    rollout: Option<Rollout>,
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields)]
struct Condition {
    key: String,
    op: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    value: Option<Value>,
    #[serde(deserialize_with = "or_default", skip_serializing_if = "Vec::is_empty")]
    values: Vec<Value>,
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields)]
struct Rollout {
    percent: f64,
    /// The attribute whose values are split, the client itself when it is empty or `instance`.
    #[serde(skip_serializing_if = "String::is_empty")]
    by: String,
}

impl Conditions {
    /// The conditions a rule is saved with, as the text they are stored as.
    pub fn parse(document: Option<Value>) -> Result<String> {
        let invalid = |e| validation(&format!("conditions are not a valid document: {e}"));
        let mut conditions: Self =
            serde_json::from_value(document.unwrap_or_else(|| json!({}))).map_err(invalid)?;
        conditions.check().map_err(|e| validation(&e))?;
        canonical(&conditions).map_err(internal)
    }

    /// Clients whose attribute `key` is `value`.
    pub fn only(key: &str, value: &str) -> Self {
        Self {
            all: vec![Condition {
                key: key.into(),
                op: "eq".into(),
                value: Some(value.into()),
                values: vec![],
            }],
            rollout: None,
        }
    }

    fn check(&mut self) -> Check {
        if self.all.len() > 20 {
            return Err("a rule may have at most 20 conditions".into());
        }
        for (i, condition) in self.all.iter_mut().enumerate() {
            if condition.key.is_empty() {
                return Err(format!("conditions[{i}].key is required"));
            }
            condition
                .check()
                .map_err(|e| format!("conditions[{i}]: {e}"))?;
        }
        if let Some(rollout) = &self.rollout {
            if !(0.0..=100.).contains(&rollout.percent) {
                return Err("rollout.percent must be between 0 and 100".into());
            }
            if rollout.by.len() > 128 {
                return Err("rollout.by must be at most 128 characters".into());
            }
        }
        Ok(())
    }

    /// Whether the client with these attributes is meant. `salt` splits each rollout differently.
    pub fn match_client(
        &self,
        attributes: &HashMap<String, String>,
        instance: &Uuid,
        salt: &str,
    ) -> bool {
        self.all.iter().all(|c| c.holds(attributes))
            && self
                .rollout
                .as_ref()
                .is_none_or(|rollout| rollout.reaches(attributes, instance, salt))
    }
}

impl Rollout {
    fn reaches(&self, attributes: &HashMap<String, String>, instance: &Uuid, salt: &str) -> bool {
        let subject: &[u8] = match self.by.as_str() {
            "" | "instance" => instance.as_bytes(),
            key => attributes.get(key).map_or(&[], |value| value.as_bytes()),
        };
        if subject.is_empty() {
            return false;
        }
        let hash = Sha256::new()
            .chain_update(salt)
            .chain_update([0])
            .chain_update(subject)
            .finalize();
        let bucket = u32::from_be_bytes([hash[0], hash[1], hash[2], hash[3]]) % 10_000;
        bucket < (self.percent * 100.) as u32
    }
}

/// Refuses a test that no client could make, of a condition or a trigger's matcher.
pub fn check_test(key: &str, op: &str, value: Option<&Value>, values: &[Value]) -> Check {
    if key.len() > 128 {
        return Err("key must be at most 128 characters".into());
    }
    if !OPS.contains(&op) {
        return Err(format!("op {op:?} is not one of {}", OPS.join(", ")));
    }
    if values.len() > 100 {
        return Err("at most 100 values".into());
    }
    for value in value.into_iter().chain(values) {
        match value {
            Value::Null => return Err("values cannot contain null".into()),
            Value::String(text) if text.len() > 256 => {
                return Err("values must be at most 256 characters".into());
            }
            Value::Array(_) | Value::Object(_) => {
                return Err("values must be strings, numbers or booleans".into());
            }
            _ => {}
        }
    }
    match op {
        "in" | "not_in" if values.is_empty() => Err(format!("{op} needs values")),
        "in" | "not_in" | "exists" | "not_exists" => Ok(()),
        _ if value.is_none() => Err(format!("{op} needs a value")),
        _ => Ok(()),
    }
}

impl Condition {
    fn check(&mut self) -> Check {
        check_test(&self.key, &self.op, self.value.as_ref(), &self.values)?;
        if matches!(self.op.as_str(), "gt" | "gte" | "lt" | "lte") {
            let number = self.value.as_ref().and_then(number);
            let number = number.ok_or_else(|| format!("{} needs a number", self.op))?;
            self.value = Some(json!(number));
        }
        Ok(())
    }

    fn holds(&self, attributes: &HashMap<String, String>) -> bool {
        let actual = attributes.get(&self.key).map_or("", String::as_str);
        if actual.is_empty() {
            return matches!(self.op.as_str(), "neq" | "not_in" | "not_exists");
        }
        let value = self.value.as_ref().unwrap_or(&Value::Null);
        let wanted = match value {
            Value::String(text) => text.clone(),
            other => other.to_string(),
        };
        let compare = |accepted: fn(Ordering) -> bool| {
            let numbers = parse_number(actual).zip(number(value));
            numbers
                .and_then(|(a, b)| a.partial_cmp(&b))
                .is_some_and(accepted)
        };
        match self.op.as_str() {
            "exists" => true,
            "eq" => equals(actual, value),
            "neq" => !equals(actual, value),
            "in" => self.values.iter().any(|value| equals(actual, value)),
            "not_in" => !self.values.iter().any(|value| equals(actual, value)),
            "starts_with" => actual.starts_with(&wanted),
            "contains" => actual.contains(&wanted),
            "icontains" => actual.to_lowercase().contains(&wanted.to_lowercase()),
            "glob" => glob(&wanted).is_some_and(|glob| glob.is_match(actual)),
            "version" => satisfies(actual, &wanted),
            "gt" => compare(Ordering::is_gt),
            "gte" => compare(Ordering::is_ge),
            "lt" => compare(Ordering::is_lt),
            "lte" => compare(Ordering::is_le),
            _ => false,
        }
    }
}

fn equals(actual: &str, wanted: &Value) -> bool {
    match wanted {
        Value::String(wanted) => actual == wanted,
        Value::Bool(wanted) => actual == if *wanted { "true" } else { "false" },
        Value::Number(wanted) => {
            parse_number(actual).is_some_and(|actual| Some(actual) == wanted.as_f64())
        }
        _ => false,
    }
}

fn number(value: &Value) -> Option<f64> {
    match value {
        Value::Number(number) => number.as_f64(),
        Value::String(text) => parse_number(text),
        _ => None,
    }
}

fn parse_number(text: &str) -> Option<f64> {
    text.trim()
        .parse()
        .ok()
        .filter(|number: &f64| number.is_finite())
}

/// `*` stands for any text and `?` for one character, whatever the case.
fn glob(pattern: &str) -> Option<Regex> {
    let pattern = regex::escape(pattern)
        .replace(r"\*", ".*")
        .replace(r"\?", ".");
    Regex::new(&format!("(?is)^{pattern}$")).ok()
}

/// Whether every comparator of `spec`, such as `>=2.4 <3`, holds.
fn satisfies(actual: &str, spec: &str) -> bool {
    let mut comparators = spec.split([' ', ',']).filter(|c| !c.is_empty()).peekable();
    comparators.peek().is_some()
        && comparators.all(|comparator| {
            let at = comparator
                .find(|c| !matches!(c, '<' | '>' | '=' | '!'))
                .unwrap_or(comparator.len());
            let (op, version) = comparator.split_at(at);
            let Some(order) = compare_versions(actual, version) else {
                return false;
            };
            match op {
                ">=" => order.is_ge(),
                "<=" => order.is_le(),
                ">" => order.is_gt(),
                "<" => order.is_lt(),
                "!=" => order.is_ne(),
                "" | "=" | "==" => order.is_eq(),
                _ => false,
            }
        })
}

/// Compares the dotted numbers two versions start with, a missing one being 0.
pub fn compare_versions(a: &str, b: &str) -> Option<Ordering> {
    let (mut a, mut b) = (version_numbers(a)?, version_numbers(b)?);
    let length = a.len().max(b.len());
    a.resize(length, 0);
    b.resize(length, 0);
    Some(a.cmp(&b))
}

fn version_numbers(version: &str) -> Option<Vec<i64>> {
    let version = version.trim();
    let version = version.strip_prefix('v').unwrap_or(version);
    let end = version
        .find(|c: char| c != '.' && !c.is_ascii_digit())
        .unwrap_or(version.len());
    version[..end]
        .trim_matches('.')
        .split('.')
        .map(|number| number.parse().ok())
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_constraints() {
        for (actual, spec, want) in [
            ("2.4.1-beta", ">=2.4", true),
            ("2.5", ">=2.1,<3", true),
            ("3.0", ">=2.1, <3", false),
            ("v1.10", ">1.9", true),
            ("120.0.6099.71", ">=120 <121", true),
            ("2.4", "!=2.4", false),
            ("2.4", "!=2.5", true),
            ("beta", ">=1", false),
            ("1.2", "", false),
            ("1.2", "==1.2.0", true),
        ] {
            assert_eq!(satisfies(actual, spec), want, "{actual} {spec}");
        }
    }

    #[test]
    fn conditions_test_attributes() {
        let attributes = HashMap::from([
            ("name".to_owned(), "Probe One".to_owned()),
            ("cost".to_owned(), " 101 ".to_owned()),
            ("paid".to_owned(), "true".to_owned()),
        ]);
        for (key, op, value, want) in [
            ("name", "glob", json!("p*?NE"), true),
            ("name", "glob", json!("probe"), false),
            ("name", "icontains", json!("ONE"), true),
            ("name", "contains", json!("ONE"), false),
            ("name", "gt", json!(1), false),
            ("cost", "eq", json!(101), true),
            ("cost", "gte", json!(101), true),
            ("cost", "lt", json!(101), false),
            ("paid", "eq", json!(true), true),
            ("missing", "eq", json!(""), false),
            ("missing", "neq", json!("x"), true),
        ] {
            let document = json!({"all": [{"key": key, "op": op, "value": value}]});
            let conditions: Conditions = serde_json::from_value(document).unwrap();
            let matched = conditions.match_client(&attributes, &Uuid::nil(), "");
            assert_eq!(matched, want, "{key} {op} {value}");
        }
    }

    #[test]
    fn numbers_are_saved_as_numbers() {
        let one = |op, value| json!({"all": [{"key": "a", "op": op, "value": value}]});
        let saved = |document| Conditions::parse(Some(document));
        assert_eq!(
            saved(one("gt", "120")).unwrap(),
            r#"{"all":[{"key":"a","op":"gt","value":120}]}"#
        );
        for value in ["0x10", "inf", "NaN", ""] {
            assert!(saved(one("gt", value)).is_err(), "{value}");
        }
        assert_eq!(Conditions::parse(None).unwrap(), "{}");
    }
}
