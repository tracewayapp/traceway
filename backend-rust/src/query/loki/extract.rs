//! The parser stages that read labels out of a line: JSON, logfmt and unpack.

use serde_json::{Map, Value};

use super::{
    ast::Key,
    line::{Line, escape},
};

const JSON_ERROR: &str = "JSONParserErr";
const LOGFMT_ERROR: &str = "LogfmtParserErr";

/// Reads the fields, or every scalar of the object when there are none.
pub fn json(line: &mut Line, fields: &[(String, Vec<Key>)]) {
    let Some(object) = object(line) else { return };
    if fields.is_empty() {
        flatten("", object, line);
        return;
    }
    let object = Value::Object(object);
    for (label, path) in fields {
        let found = path.iter().try_fold(&object, |value, key| match key {
            Key::Field(name) => value.as_object()?.get(name),
            Key::Item(index) => value.as_array()?.get(*index),
        });
        if let Some(value) = found {
            line.extract(label, text(value.clone()));
        }
    }
}

/// Undoes how Promtail packs a line: its labels, and its text under `_entry`.
pub fn unpack(line: &mut Line) {
    let Some(object) = object(line) else { return };
    for (name, value) in object {
        match value {
            Value::String(text) if name == "_entry" => line.body = text,
            Value::String(text) => line.extract(&escape(&name), text),
            _ => {}
        }
    }
}

/// The object a line holds, or a failed line.
fn object(line: &mut Line) -> Option<Map<String, Value>> {
    let details = match serde_json::from_str(&line.body) {
        Ok(Value::Object(object)) => return Some(object),
        Ok(_) => "the line is not a JSON object".to_owned(),
        Err(e) => e.to_string(),
    };
    line.fail(JSON_ERROR, details);
    None
}

fn text(value: Value) -> String {
    match value {
        Value::String(text) => text,
        Value::Null => String::new(),
        other => other.to_string(),
    }
}

/// Makes each scalar a label, nested names joined by underscores. Arrays are left out.
fn flatten(prefix: &str, object: Map<String, Value>, line: &mut Line) {
    for (key, value) in object {
        let name = format!("{prefix}{}", escape(&key));
        match value {
            Value::Object(inner) => flatten(&format!("{name}_"), inner, line),
            Value::Array(_) | Value::Null => {}
            value => line.extract(&name, text(value)),
        }
    }
}

pub fn logfmt(line: &mut Line, strict: bool, keep_empty: bool, fields: &[(String, String)]) {
    let (pairs, malformed) = pairs(&line.body, strict);
    if let Some(details) = malformed {
        line.fail(LOGFMT_ERROR, details);
    }
    if fields.is_empty() {
        for (key, value) in pairs {
            if keep_empty || !value.is_empty() {
                line.extract(&escape(&key), value);
            }
        }
        return;
    }
    for (label, field) in fields {
        for (_, value) in pairs.iter().filter(|(key, _)| key == field) {
            line.extract(label, value.clone());
        }
    }
}

/// The key=value pairs of a line. A malformed one is skipped, or in strict mode ends the line, with
/// what is wrong with it.
fn pairs(line: &str, strict: bool) -> (Vec<(String, String)>, Option<String>) {
    let blank = |c: char| c <= ' ';
    let mut pairs = vec![];
    let mut rest = line.trim_start_matches(blank);
    while !rest.is_empty() {
        let end = rest.find(|c| blank(c) || matches!(c, '=' | '"'));
        let (key, after) = rest.split_at(end.unwrap_or(rest.len()));
        let word_end = |text: &str| text.find(blank).unwrap_or(text.len());
        let (value, next) = if key.is_empty() || after.starts_with('"') {
            let at = line.len() - after.len() + 1;
            let reason = format!("unexpected character at position {at}");
            (Err(reason), &after[word_end(after)..])
        } else if let Some(value) = after.strip_prefix('=') {
            if value.starts_with('"') {
                quoted(value, key)
            } else {
                let (value, next) = value.split_at(word_end(value));
                (Ok(value.to_owned()), next)
            }
        } else {
            (Ok(String::new()), after)
        };
        match value {
            Ok(value) => pairs.push((key.to_owned(), value)),
            Err(reason) if strict => return (pairs, Some(reason)),
            Err(_) => {}
        }
        rest = next.trim_start_matches(blank);
    }
    (pairs, None)
}

/// The value of the quoted string `text` starts with, and what follows it.
fn quoted<'a>(text: &'a str, key: &str) -> (Result<String, String>, &'a str) {
    let mut escaped = false;
    let end = text.char_indices().skip(1).find(|(_, c)| {
        let closes = !escaped && *c == '"';
        escaped = !escaped && *c == '\\';
        closes
    });
    let Some((end, _)) = end else {
        return (Err(format!("unterminated quoted value for {key}")), "");
    };
    let (literal, next) = text.split_at(end + 1);
    let value = serde_json::from_str(literal);
    (
        value.map_err(|_| format!("invalid quoted value for {key}")),
        next,
    )
}

#[cfg(test)]
mod tests {
    use super::pairs;

    #[test]
    fn logfmt_pairs() {
        let read = |line, strict| {
            let (found, error) = pairs(line, strict);
            let found: Vec<String> = found.iter().map(|(k, v)| format!("{k}={v}")).collect();
            (found.join("|"), error)
        };
        let line = r#"a=1 b="x \"y\"" flag  =bad c"d e= f=é g="\q" h=2"#;
        assert_eq!(
            read(line, false),
            (r#"a=1|b=x "y"|flag=|e=|f=é|h=2"#.to_owned(), None)
        );
        assert_eq!(
            read(line, true),
            (
                r#"a=1|b=x "y"|flag="#.to_owned(),
                Some("unexpected character at position 23".to_owned())
            )
        );
        assert_eq!(read(r#"a="open"#, false), (String::new(), None));
        assert!(read(r#"a="open"#, true).1.unwrap().contains("unterminated"));
    }
}
