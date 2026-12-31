//! Loki's patterns: literal text with `<name>` and `<_>` captures.

use crate::query::is_label_name;

/// A pattern. Two captures never touch, and the literal before the first one may be empty.
#[derive(Debug)]
pub struct Pattern {
    head: String,
    /// Each capture with the literal it runs to, which only the last one may lack.
    captures: Vec<(String, String)>,
}

impl Pattern {
    pub fn parse(text: &str) -> Result<Self, String> {
        if text.is_empty() {
            return Err("the pattern is empty".into());
        }
        let mut pattern = Self {
            head: String::new(),
            captures: vec![],
        };
        let mut rest = text;
        while !rest.is_empty() {
            let name = rest
                .strip_prefix('<')
                .and_then(|open| open.split_once('>'))
                .map(|(name, _)| name)
                .filter(|name| is_label_name(name));
            let literal = match pattern.captures.last_mut() {
                Some((_, until)) => until,
                None => &mut pattern.head,
            };
            let Some(name) = name else {
                let mut others = rest.char_indices().skip(1);
                let next = others
                    .find(|(_, c)| *c == '<')
                    .map_or(rest.len(), |(at, _)| at);
                literal.push_str(&rest[..next]);
                rest = &rest[next..];
                continue;
            };
            if literal.is_empty() && !pattern.captures.is_empty() {
                return Err("two captures must be separated by literal text".into());
            }
            if name != "_" && pattern.names().any(|seen| seen == name) {
                return Err(format!("the capture <{name}> appears twice"));
            }
            pattern.captures.push((name.to_owned(), String::new()));
            rest = &rest[name.len() + 2..];
        }
        Ok(pattern)
    }

    /// The labels it captures.
    pub fn names(&self) -> impl Iterator<Item = &str> {
        let names = self.captures.iter().map(|(name, _)| name.as_str());
        names.filter(|name| *name != "_")
    }

    /// The captures of a line. A literal the line lacks ends the match, and the capture before it
    /// takes the rest.
    pub fn capture(&self, line: &str) -> Vec<(&str, String)> {
        let mut found = vec![];
        let Some(mut line) = line.strip_prefix(&self.head) else {
            return found;
        };
        for (name, until) in &self.captures {
            let split = line.split_once(until).filter(|_| !until.is_empty());
            if name != "_" {
                let value = split.map_or(line, |(value, _)| value);
                found.push((name.as_str(), value.to_owned()));
            }
            let Some((_, rest)) = split else { break };
            line = rest;
        }
        found
    }

    /// Whether the whole line fits, for `|>`.
    pub fn matches(&self, line: &str) -> bool {
        let Some(mut line) = line.strip_prefix(&self.head) else {
            return false;
        };
        let Some(((_, end), captures)) = self.captures.split_last() else {
            return line.is_empty();
        };
        for (_, until) in captures {
            let Some((_, rest)) = line.split_once(until) else {
                return false;
            };
            line = rest;
        }
        line.ends_with(end)
    }
}

#[cfg(test)]
mod tests {
    use super::Pattern;

    #[test]
    fn captures_run_to_the_next_literal() {
        let pattern = Pattern::parse("<ip> - <_> \"<method> <path>\"").unwrap();
        let line = "10.0.0.1 - bob \"GET /pay\"";
        let captured = pattern.capture(line);
        let captured: Vec<_> = captured.iter().map(|(n, v)| (*n, v.as_str())).collect();
        assert_eq!(
            captured,
            [("ip", "10.0.0.1"), ("method", "GET"), ("path", "/pay")]
        );
        assert!(pattern.matches(line) && !pattern.matches("10.0.0.1 - bob"));
        assert_eq!(pattern.capture("a - b c"), [("ip", "a".to_owned())]);
        assert_eq!(Pattern::parse("<1> <é>").unwrap().names().count(), 0);
    }

    #[test]
    fn refuses_what_cannot_be_told_apart() {
        for bad in ["", "<a><b>", "<a> <a>"] {
            assert!(Pattern::parse(bad).is_err(), "{bad}");
        }
    }
}
