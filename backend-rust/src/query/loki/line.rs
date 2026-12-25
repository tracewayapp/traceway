//! A log record as LogQL sees it: a line of text and its labels.

use std::collections::BTreeMap;

use promql_parser::label::Matcher;

use crate::query::Labels;

pub const UNKNOWN_SERVICE: &str = "unknown_service";
/// The levels in the order `log_level::LEVEL_SQL` numbers them.
pub const LEVELS: [&str; 7] = [
    "unknown", "trace", "debug", "info", "warn", "error", "critical",
];
/// The label that says what a stage could not do with a line.
pub const ERROR: &str = "__error__";
pub const ERROR_DETAILS: &str = "__error_details__";

/// Where a label comes from, which clients show and metrics group by.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Stream,
    /// What a record says of itself. It joins the labels of a metric only when the query names it.
    Metadata,
    Parsed,
}

#[derive(Clone, Debug)]
pub struct Label {
    pub value: String,
    pub kind: Kind,
}

/// One log line while its pipeline runs.
pub struct Line {
    /// Nanoseconds since 1970.
    pub at: i64,
    pub body: String,
    pub labels: BTreeMap<String, Label>,
    /// What `unwrap` read from a label.
    pub value: f64,
}

/// Whether the name belongs to the query language, so that no attribute or field can take it.
pub fn is_reserved(name: &str) -> bool {
    is_error(name) || name == "__name__"
}

pub fn is_error(name: &str) -> bool {
    matches!(name, ERROR | ERROR_DETAILS)
}

/// The label an attribute or a field becomes: one underscore for each byte a label name cannot hold.
pub fn escape(name: &str) -> String {
    if name.is_empty() {
        return "_".into();
    }
    let bytes = name.bytes().enumerate();
    bytes
        .map(|(i, b)| match b {
            b'_' | b'a'..=b'z' | b'A'..=b'Z' => b as char,
            b'0'..=b'9' if i > 0 => b as char,
            _ => '_',
        })
        .collect()
}

impl Line {
    pub fn get(&self, name: &str) -> &str {
        self.labels.get(name).map_or("", |label| &label.value)
    }

    pub fn fits(&self, matchers: &[Matcher]) -> bool {
        matchers.iter().all(|m| m.is_match(self.get(&m.name)))
    }

    /// Adds a label unless the value is empty or one of that name came first.
    fn add(&mut self, name: &str, value: String, kind: Kind) {
        if !value.is_empty() && !self.labels.contains_key(name) {
            self.labels.insert(name.to_owned(), Label { value, kind });
        }
    }

    fn add_attributes(&mut self, attributes: Labels, kind: Kind) {
        for (key, value) in attributes {
            let mut name = escape(&key);
            if is_reserved(&name) {
                name.push_str("_extracted");
            }
            self.add(&name, value, kind);
        }
    }

    /// Sets a label, which keeps the kind it has. An empty value removes it.
    pub fn set(&mut self, name: &str, value: String) {
        if value.is_empty() {
            self.labels.remove(name);
        } else if let Some(label) = self.labels.get_mut(name) {
            label.value = value;
        } else {
            self.set_as_parsed(name, value);
        }
    }

    pub fn set_as_parsed(&mut self, name: &str, value: String) {
        let kind = Kind::Parsed;
        self.labels.insert(name.to_owned(), Label { value, kind });
    }

    /// Sets a label a parser stage found. One that would replace what the record itself says gets
    /// `_extracted` after its name.
    pub fn extract(&mut self, name: &str, value: String) {
        let mut name = name.to_owned();
        while is_reserved(&name)
            || self
                .labels
                .get(&name)
                .is_some_and(|label| label.kind != Kind::Parsed)
        {
            name.push_str("_extracted");
        }
        self.set(&name, value);
    }

    pub fn failed(&self) -> bool {
        self.labels.contains_key(ERROR)
    }

    /// Records what a stage could not do. The first failure of a line stays.
    pub fn fail(&mut self, kind: &str, details: String) {
        if !self.failed() {
            self.set_as_parsed(ERROR, kind.to_owned());
            if !details.is_empty() {
                self.set_as_parsed(ERROR_DETAILS, details);
            }
        }
    }

    /// The labels `keep` picks, by name.
    pub fn labels(&self, keep: impl Fn(&str, Kind) -> bool) -> Labels {
        let kept = self.labels.iter().filter(|(k, v)| keep(k, v.kind));
        kept.map(|(k, v)| (k.clone(), v.value.clone())).collect()
    }

    pub fn labels_of(&self, kind: Kind) -> Labels {
        self.labels(|_, k| k == kind)
    }
}

/// What a log query reads of a stored record.
#[derive(Default)]
pub struct Record {
    pub at: i64,
    pub service: String,
    pub body: String,
    pub trace_id: String,
    pub span_id: String,
    pub scope_name: String,
    pub severity_text: String,
    pub severity_number: u8,
    pub resource: Labels,
    pub log: Labels,
    pub scope: Labels,
}

impl Record {
    /// The record's own fields come before any attribute, so an attribute named detected.level cannot
    /// replace the level SQL filters on.
    pub fn into_line(self) -> Line {
        let level = self.level().to_owned();
        let service = if self.service.is_empty() {
            UNKNOWN_SERVICE.to_owned()
        } else {
            self.service
        };
        let number = match self.severity_number {
            0 => String::new(),
            number => number.to_string(),
        };
        let mut line = Line {
            at: self.at,
            body: self.body,
            labels: BTreeMap::new(),
            value: 0.,
        };
        line.add("service_name", service, Kind::Stream);
        for (name, value) in [
            ("detected_level", level),
            ("severity_text", self.severity_text),
            ("severity_number", number),
            ("trace_id", self.trace_id),
            ("span_id", self.span_id),
            ("scope_name", self.scope_name),
        ] {
            line.add(name, value, Kind::Metadata);
        }
        line.add_attributes(self.resource, Kind::Stream);
        line.add_attributes(self.log, Kind::Metadata);
        line.add_attributes(self.scope, Kind::Metadata);
        line
    }

    fn level(&self) -> &'static str {
        LEVELS[match self.severity_text.to_uppercase().as_str() {
            "FATAL" | "CRITICAL" => 6,
            "ERROR" => 5,
            "WARN" | "WARNING" => 4,
            "INFO" => 3,
            "DEBUG" => 2,
            "TRACE" => 1,
            _ => self.severity_number.div_ceil(4).min(6).into(),
        }]
    }

    /// Whether the record has every tag of a dashboard filter. The filters of a shared dashboard name
    /// original attributes: escaping a key, or choosing one scope when two disagree, could show the
    /// records of another account.
    pub fn has_tags(&self, tags: &crate::query::TagFilters) -> bool {
        tags.iter().all(|(key, wanted)| {
            if key == "server_name" {
                return self.service == *wanted;
            }
            let scopes = [&self.resource, &self.log, &self.scope];
            let mut values = scopes.iter().filter_map(|scope| scope.get(key)).peekable();
            values.peek().is_some() && values.all(|value| value == wanted)
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_record_becomes_a_labelled_line() {
        let record = Record {
            trace_id: "t1".into(),
            resource: [
                ("trace.id".into(), "r".into()),
                ("__error__".into(), "e".into()),
                ("é".into(), "u".into()),
                ("9x".into(), "n".into()),
            ]
            .into(),
            ..Record::default()
        };
        let mut line = record.into_line();
        for (name, value) in [
            ("service_name", "unknown_service"),
            ("trace_id", "t1"),
            ("__error___extracted", "e"),
            ("__", "u"),
            ("_x", "n"),
            ("severity_number", ""),
        ] {
            assert_eq!(line.get(name), value, "{name}");
        }
        line.extract("a", "1".into());
        line.extract("a", "2".into());
        assert_eq!(line.get("a"), "2");
        line.extract("trace_id", "x".into());
        assert_eq!(line.get("trace_id_extracted"), "x");
        line.extract("a", String::new());
        assert!(!line.labels.contains_key("a"));
    }

    #[test]
    fn a_tag_two_scopes_disagree_about_does_not_match() {
        let tagged = |value: &str| Labels::from([("tenant".into(), value.into())]);
        let filter = crate::query::TagFilters::from([("tenant".into(), "a".into())]);
        let mut record = Record {
            resource: tagged("a"),
            ..Record::default()
        };
        assert!(record.has_tags(&filter));
        record.log = tagged("b");
        assert!(!record.has_tags(&filter));
        assert!(!Record::default().has_tags(&filter));
    }
}
