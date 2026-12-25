//! What a pass reports: a line of `key=value` pairs, which are attributes of the exported record too.

use std::fmt::Display;

use crate::monitoring;

pub struct Event {
    name: &'static str,
    pairs: Vec<(&'static str, String)>,
}

impl Event {
    pub fn new(name: &'static str) -> Self {
        Self {
            name,
            pairs: vec![],
        }
    }

    pub fn with(mut self, key: &'static str, value: impl Display) -> Self {
        self.pairs.push((key, value.to_string()));
        self
    }

    pub fn log(self) {
        self.write("");
    }

    pub fn warn(self) {
        self.write("WARNING: ");
    }

    fn write(self, severity: &str) {
        let attributes: Vec<_> = self
            .pairs
            .iter()
            .map(|(key, value)| (format!("rollup_repair.{key}"), value))
            .collect();
        let mut fields = vec![("rollup_repair.event", self.name)];
        fields.extend(attributes.iter().map(|(key, value)| (&**key, &***value)));
        monitoring::log_fields(&format!("{severity}{}", self.line()), &fields);
    }

    fn line(&self) -> String {
        let mut line = format!("metric rollup repair: {}", self.name);
        for (key, value) in &self.pairs {
            if value.contains([' ', '\t', '\n', '"']) {
                line += &format!(" {key}={value:?}");
            } else {
                line += &format!(" {key}={value}");
            }
        }
        line
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_values_with_blanks_are_quoted() {
        let event = Event::new("partition_skipped")
            .with("partition", "202601")
            .with("reason", "disk full");
        assert_eq!(
            event.line(),
            r#"metric rollup repair: partition_skipped partition=202601 reason="disk full""#
        );
    }
}
