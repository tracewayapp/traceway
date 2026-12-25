//! Runs a line through the stages of a query.

use std::{collections::BTreeSet, sync::LazyLock};

use regex::Regex;

use super::{
    ast::{LabelFilter, LabelSource, LineFilter, LineTest, Stage, Unit},
    extract,
    line::Line,
    template::Template,
};
use crate::error::{Result, err};

const TEMPLATE_ERROR: &str = "TemplateFormatErr";
const FILTER_ERROR: &str = "LabelFilterErr";
const SAMPLE_ERROR: &str = "SampleExtractionErr";
/// How much text the templates of one query may write.
const MAX_RENDERED: usize = 64 << 20;

pub struct Pipeline<'a> {
    stages: &'a [Stage],
    rendered: usize,
}

impl<'a> Pipeline<'a> {
    pub fn new(stages: &'a [Stage]) -> Self {
        Self {
            stages,
            rendered: 0,
        }
    }

    /// Whether the line is kept.
    pub fn run(&mut self, line: &mut Line) -> Result<bool> {
        for stage in self.stages {
            match stage {
                Stage::Line(filter) => {
                    if !filter.holds(&line.body) {
                        return Ok(false);
                    }
                }
                Stage::Labels(filter) => {
                    if !filter.holds(line) {
                        return Ok(false);
                    }
                }
                Stage::Json(fields) => extract::json(line, fields),
                Stage::Logfmt {
                    strict,
                    keep_empty,
                    fields,
                } => extract::logfmt(line, *strict, *keep_empty, fields),
                Stage::Unpack => extract::unpack(line),
                Stage::Regexp(regex) => {
                    let body = std::mem::take(&mut line.body);
                    if let Some(found) = regex.captures(&body) {
                        for name in regex.capture_names().flatten() {
                            let value = found.name(name).map_or("", |m| m.as_str());
                            line.extract(name, value.to_owned());
                        }
                    }
                    line.body = body;
                }
                Stage::Pattern(pattern) => {
                    for (name, value) in pattern.capture(&line.body) {
                        line.extract(name, value);
                    }
                }
                Stage::Decolorize => {
                    if line.body.contains('\x1b') {
                        line.body = decolorized(&line.body);
                    }
                }
                Stage::LineFormat(template) => {
                    if let Some(body) = self.render(template, line)? {
                        line.body = body;
                    }
                }
                Stage::LabelFormat(assignments) => self.label_format(assignments, line)?,
                Stage::Drop(items) => {
                    let dropped = |k: &str, v: &str| items.iter().any(|item| item.covers(k, v));
                    line.labels.retain(|k, v| !dropped(k, &v.value));
                }
                Stage::Keep(items) => {
                    let kept = |k: &str, v: &str| items.iter().any(|item| item.covers(k, v));
                    line.labels.retain(|k, v| kept(k, &v.value));
                }
                Stage::Unwrap { label, unit } => unwrap(line, label, *unit),
            }
        }
        Ok(true)
    }

    /// What a template writes for the line, or nothing when it fails, which the line then says.
    fn render(&mut self, template: &Template, line: &mut Line) -> Result<Option<String>> {
        match template.render(line) {
            Ok(text) => {
                self.rendered += text.len();
                if self.rendered > MAX_RENDERED {
                    return Err(err(
                        400,
                        &format!(
                            "the templates write more than {} MiB; shorten the range or narrow the stream selector",
                            MAX_RENDERED >> 20
                        ),
                    ));
                }
                Ok(Some(text))
            }
            Err(details) => {
                line.fail(TEMPLATE_ERROR, details);
                Ok(None)
            }
        }
    }

    /// Sets labels, which all read the line as it was before the stage. A label another one was
    /// renamed from goes.
    fn label_format(
        &mut self,
        assignments: &[(String, LabelSource)],
        line: &mut Line,
    ) -> Result<()> {
        let mut values = vec![];
        for (name, source) in assignments {
            let value = match source {
                LabelSource::Label(from) => line.labels.get(from).map(|label| label.value.clone()),
                LabelSource::Template(template) => self.render(template, line)?,
            };
            values.extend(value.map(|value| (name, source, value)));
        }
        let written: BTreeSet<&String> = values.iter().map(|(name, ..)| *name).collect();
        for (_, source, _) in &values {
            if let LabelSource::Label(from) = source
                && !written.contains(from)
            {
                line.labels.remove(from);
            }
        }
        for (name, source, value) in values {
            match source {
                LabelSource::Label(_) => line.set_as_parsed(name, value),
                LabelSource::Template(_) => line.set(name, value),
            }
        }
        Ok(())
    }
}

/// The line without the escape sequences that color it.
fn decolorized(body: &str) -> String {
    static SEQUENCE: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"\x1b\[[0-9;?]*[ -/]*[@-~]").unwrap());
    SEQUENCE.replace_all(body, "").into_owned()
}

fn unwrap(line: &mut Line, label: &str, unit: Unit) {
    let read = match line.labels.get(label) {
        Some(label) => unit.read(&label.value),
        None => Err(format!("the label {label} is missing")),
    };
    match read {
        Ok(value) => line.value = value,
        Err(details) => line.fail(SAMPLE_ERROR, details),
    }
}

impl LineFilter {
    fn holds(&self, body: &str) -> bool {
        let found = self.any.iter().any(|test| match test {
            LineTest::Contains(text) => body.contains(text),
            LineTest::Regex(regex) => regex.is_match(body),
            LineTest::Pattern(pattern) => pattern.matches(body),
        });
        found == self.keep
    }
}

impl LabelFilter {
    /// Whether the line passes. One whose label cannot be compared passes and says why, and so does
    /// one that failed before: only a filter on text drops it.
    fn holds(&self, line: &mut Line) -> bool {
        match self {
            Self::Text(matcher) => matcher.is_match(line.get(&matcher.name)),
            Self::All(filters) => filters.iter().all(|filter| filter.holds(line)),
            Self::Any(filters) => filters.iter().any(|filter| filter.holds(line)),
            Self::Number {
                label,
                comparison,
                unit,
                value,
            } => {
                if line.failed() {
                    return true;
                }
                let Some(found) = line.labels.get(label) else {
                    return false;
                };
                match unit.read(&found.value) {
                    Ok(number) => comparison.holds(number, *value),
                    Err(details) => {
                        line.fail(FILTER_ERROR, details);
                        true
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        models::logql::Record,
        query::loki::{parse::Parsed, parse::parse},
    };

    fn run(stages: &str, body: &str) -> Option<(String, String)> {
        let Ok(Parsed::Log(query)) = parse(&format!("{{a=\"b\"}} {stages}")) else {
            panic!("{stages}");
        };
        let record = Record {
            body: body.into(),
            ..Record::default()
        };
        let mut line = record.into_line();
        let kept = Pipeline::new(&query.stages).run(&mut line).unwrap();
        line.labels
            .retain(|name, _| name != "service_name" && name != "detected_level");
        let labels = line.labels.iter().map(|(k, v)| format!("{k}={}", v.value));
        kept.then(|| (line.body.clone(), labels.collect::<Vec<_>>().join(" ")))
    }

    #[test]
    fn stages_change_the_line() {
        let object = r#"{"a":{"b":1,"c d":"x"},"list":[1,2],"n":null}"#;
        for (stages, body, text, labels) in [
            ("| json", object, object, "a_b=1 a_c_d=x"),
            (
                r#"| json x="list[1]", y="a[\"c d\"]""#,
                object,
                object,
                "x=2 y=x",
            ),
            (
                "| unpack",
                r#"{"_entry":"line","k":"v","n":1}"#,
                "line",
                "k=v",
            ),
            (
                "| logfmt",
                "a=1 b= trace.id=x",
                "a=1 b= trace.id=x",
                "a=1 trace_id=x",
            ),
            ("| logfmt --keep-empty c=\"a\"", "a=1 b=", "a=1 b=", "c=1"),
            (
                r#"| regexp "(?P<n>[0-9]+)" | label_format m=n"#,
                "id 7",
                "id 7",
                "m=7",
            ),
            (
                "| pattern `<m> <_>` | line_format `{{.m | lower}}`",
                "GET /",
                "get",
                "m=GET",
            ),
            (
                "| logfmt | label_format a=b, b=a",
                "a=1 b=2",
                "a=1 b=2",
                "a=2 b=1",
            ),
            (
                "| logfmt | drop a, b=\"2\", c=\"0\"",
                "a=1 b=2 c=3",
                "a=1 b=2 c=3",
                "c=3",
            ),
            ("| logfmt | keep a, b=\"0\"", "a=1 b=2", "a=1 b=2", "a=1"),
            ("| decolorize", "\x1b[31mred\x1b[0m", "red", ""),
        ] {
            let wanted = Some((text.to_owned(), labels.to_owned()));
            assert_eq!(run(stages, body), wanted, "{stages}");
        }
    }

    #[test]
    fn filters() {
        for (stages, kept) in [
            ("|= `x` or `needle`", true),
            ("!= `x` or `needle`", false),
            ("|~ `n.{2}dle`", true),
            ("|> `<_>needle<_>`", true),
            ("!> `<_>needle<_>`", false),
            ("| logfmt | took > 1s", true),
            ("| logfmt | took > 2s", false),
            ("| logfmt | size >= 1KB size < 1.1KB", true),
            ("| logfmt | missing != 1", false),
            ("| logfmt | n = -1", true),
            // `and` binds tighter than `or`.
            ("| logfmt | n = 0 and size > 0 or took = 1500ms", true),
            ("| logfmt | took = 1500ms or n = 0 and size = 0", true),
            ("| logfmt | (took = 1500ms or n = 0) and size = 0", false),
            // What cannot be compared passes.
            ("| logfmt | text > 1", true),
            ("| logfmt | text > 1 | took > 1h", true),
            ("| logfmt | text > 1 | __error__ = ``", false),
        ] {
            let line = "needle took=1.5s size=1024 n=-1 text=word";
            assert_eq!(run(stages, line).is_some(), kept, "{stages}");
        }
    }
}
