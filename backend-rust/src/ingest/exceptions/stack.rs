//! The text an issue is shown and grouped by, from what the different SDKs send.

use crate::models::otlp::{ArrayValue, KeyValue, Value as Field};

const UNKNOWN: &str = "unknown exception";

/// `type: message` and the stack under it.
pub fn format(exception: &str, message: &str, stack: &str) -> String {
    let header = [exception, message]
        .into_iter()
        .filter(|part| !part.is_empty())
        .collect::<Vec<_>>()
        .join(": ");
    let has_header = !exception.is_empty() && stack.starts_with(exception);
    match (header.is_empty(), stack.is_empty()) {
        (true, true) => UNKNOWN.into(),
        (false, true) => header,
        (false, false) if !has_header => format!("{header}\n{stack}"),
        _ => stack.into(),
    }
}

/// The stack of a browser exception from Honeycomb's SDK, which sends its frames as parallel arrays.
pub fn honeycomb(exception: &str, message: &str, attributes: &[KeyValue]) -> Option<String> {
    let urls = strings(attributes, "exception.structured_stacktrace.urls");
    if urls.is_empty() {
        return None;
    }
    let functions = strings(attributes, "exception.structured_stacktrace.functions");
    let lines = integers(attributes, "exception.structured_stacktrace.lines");
    let columns = integers(attributes, "exception.structured_stacktrace.columns");
    let mut out = match format(exception, message, "") {
        header if header == UNKNOWN => vec![],
        header => vec![header],
    };
    for (at, url) in urls.iter().enumerate() {
        if let Some(function) = functions.get(at).filter(|name| !name.is_empty()) {
            out.push(format!("{function}()"));
        }
        let line = lines.get(at).copied().unwrap_or_default();
        let column = columns.get(at).copied().unwrap_or_default();
        out.push(format!("    {url}:{line}:{column}"));
    }
    Some(out.join("\n"))
}

/// The same for its Android SDK, whose exceptions keep their own header.
pub fn android_frames(attributes: &[KeyValue]) -> Option<String> {
    let classes = strings(attributes, "exception.structured_stacktrace.classes");
    if classes.is_empty() {
        return None;
    }
    let methods = strings(attributes, "exception.structured_stacktrace.methods");
    let files = strings(attributes, "exception.structured_stacktrace.source_files");
    let lines = integers(attributes, "exception.structured_stacktrace.lines");
    let frames = classes.iter().enumerate().map(|(at, class)| {
        let method = methods.get(at).copied().unwrap_or_default();
        let file = files.get(at).copied().unwrap_or_default();
        match lines.get(at) {
            Some(line) if *line > 0 => format!("\tat {class}.{method}({file}:{line})"),
            _ => format!("\tat {class}.{method}({file})"),
        }
    });
    Some(frames.collect::<Vec<_>>().join("\n"))
}

fn array<'a>(attributes: &'a [KeyValue<'a>], key: &str) -> Option<&'a ArrayValue<'a>> {
    attributes
        .iter()
        .filter(|attribute| attribute.key == key)
        .find_map(
            |attribute| match attribute.value.as_ref()?.value.as_ref()? {
                Field::ArrayValue(array) => Some(array),
                _ => None,
            },
        )
}

fn strings<'a>(attributes: &'a [KeyValue<'a>], key: &str) -> Vec<&'a str> {
    let items = array(attributes, key).into_iter().flat_map(|a| &a.values);
    items
        .map(|item| match &item.value {
            Some(Field::StringValue(text)) => text,
            _ => "",
        })
        .collect()
}

fn integers(attributes: &[KeyValue], key: &str) -> Vec<i64> {
    let items = array(attributes, key).into_iter().flat_map(|a| &a.values);
    items
        .map(|item| match item.value {
            Some(Field::IntValue(number)) => number,
            Some(Field::DoubleValue(number)) => number as i64,
            _ => 0,
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::otlp::AnyValue;

    #[test]
    fn a_stack_gets_the_header_it_lacks() {
        assert_eq!(format("", "", ""), "unknown exception");
        assert_eq!(format("E", "bad", ""), "E: bad");
        assert_eq!(format("", "bad", "at x"), "bad\nat x");
        assert_eq!(format("E", "bad", "E: bad\nat x"), "E: bad\nat x");
        assert_eq!(format("E", "", "at x"), "E\nat x");
        assert_eq!(format("", "", "at x"), "at x");
    }

    #[test]
    fn frames_in_parallel_arrays_become_a_stack() {
        fn list<'a>(key: &'static str, values: Vec<Field<'a>>) -> KeyValue<'a> {
            KeyValue {
                key,
                value: Some(AnyValue {
                    value: Some(Field::ArrayValue(ArrayValue {
                        values: values
                            .into_iter()
                            .map(|value| AnyValue { value: Some(value) })
                            .collect(),
                    })),
                }),
                ..Default::default()
            }
        }
        let text = Field::StringValue;
        let frames = [
            list(
                "exception.structured_stacktrace.urls",
                vec![text("a.js"), text("b.js")],
            ),
            list(
                "exception.structured_stacktrace.functions",
                vec![text("run")],
            ),
            list(
                "exception.structured_stacktrace.lines",
                vec![Field::IntValue(3), Field::DoubleValue(4.)],
            ),
        ];
        let expected = "E: bad\nrun()\n    a.js:3:0\n    b.js:4:0";
        assert_eq!(honeycomb("E", "bad", &frames).unwrap(), expected);
        assert!(android_frames(&frames).is_none());
        let frames = [
            list(
                "exception.structured_stacktrace.classes",
                vec![text("com.app.Main"), text("com.app.B")],
            ),
            list("exception.structured_stacktrace.methods", vec![text("run")]),
            list(
                "exception.structured_stacktrace.source_files",
                vec![text("Main.kt")],
            ),
            list(
                "exception.structured_stacktrace.lines",
                vec![Field::IntValue(3)],
            ),
        ];
        let expected = "\tat com.app.Main.run(Main.kt:3)\n\tat com.app.B.()";
        assert_eq!(android_frames(&frames).unwrap(), expected);
        assert!(honeycomb("", "", &frames).is_none());
    }
}
