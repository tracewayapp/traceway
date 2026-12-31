//! The report Playwright's `json` reporter writes.

use std::{path::Path, sync::LazyLock};

use regex::Regex;
use serde::Deserialize;

use super::{
    report::{self, Status},
    sandbox,
};

const MAX_ERROR: usize = 2000;
const MAX_SCREENSHOT: usize = 4 << 20;

#[derive(Default, Deserialize)]
#[serde(default)]
pub struct Report {
    stats: Stats,
    errors: Vec<Error>,
    #[serde(flatten)]
    root: Suite,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Stats {
    duration: f64,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Error {
    message: Option<String>,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Suite {
    suites: Vec<Suite>,
    specs: Vec<Spec>,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Spec {
    title: String,
    ok: bool,
    tests: Vec<Test>,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Test {
    results: Vec<Attempt>,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Attempt {
    status: Option<String>,
    error: Option<Error>,
    errors: Vec<Error>,
    attachments: Vec<Attachment>,
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Attachment {
    content_type: String,
    path: Option<String>,
}

impl Suite {
    fn collect<'a>(&'a self, found: &mut Vec<&'a Spec>) {
        found.extend(&self.specs);
        for suite in &self.suites {
            suite.collect(found);
        }
    }
}

impl Spec {
    fn failures(&self) -> impl Iterator<Item = &Attempt> {
        let attempts = self.tests.iter().flat_map(|test| &test.results);
        attempts.filter(|attempt| !matches!(attempt.status.as_deref(), Some("passed" | "skipped")))
    }
}

impl Attempt {
    fn message(&self) -> &str {
        let error = self
            .error
            .as_ref()
            .and_then(|error| error.message.as_deref());
        error
            .or_else(|| first_message(&self.errors))
            .unwrap_or("test failed")
    }

    fn screenshot(&self, directory: &Path) -> Option<Vec<u8>> {
        self.attachments
            .iter()
            .filter(|file| file.content_type == "image/png")
            .filter_map(|file| file.path.as_deref())
            .find_map(|path| sandbox::read(directory, Path::new(path), MAX_SCREENSHOT).ok())
    }
}

fn first_message(errors: &[Error]) -> Option<&str> {
    errors.first()?.message.as_deref()
}

impl Report {
    pub fn parse(written: &[u8]) -> serde_json::Result<Self> {
        serde_json::from_slice(written)
    }

    /// What became of the check whose script ran in `directory` and printed `output`.
    pub fn summary(&self, directory: &Path, output: String) -> report::Report {
        let mut specs = Vec::new();
        self.root.collect(&mut specs);
        let latency_ms = self.stats.duration;
        if !specs.is_empty() && specs.iter().all(|spec| spec.ok) {
            return report::Report {
                status: Status::Up,
                latency_ms,
                ..report::Report::default()
            };
        }
        let failures = || {
            specs
                .iter()
                .flat_map(|spec| spec.failures().map(move |f| (spec, f)))
        };
        let error = if specs.is_empty() {
            let error = first_message(&self.errors);
            error.unwrap_or("the script contains no tests").to_owned()
        } else {
            let first = failures().next();
            first.map_or_else(String::new, |(spec, attempt)| {
                format!("{}: {}", spec.title, attempt.message())
            })
        };
        report::Report {
            latency_ms,
            screenshot: failures()
                .find_map(|(_, attempt)| attempt.screenshot(directory))
                .unwrap_or_default(),
            ..report::Report::down(plain(&error), output)
        }
    }
}

/// The text without its terminal colors, cut to what a run keeps.
fn plain(text: &str) -> String {
    static COLOR: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"\x1b\[[0-9;]*m").expect("a valid pattern"));
    let text = COLOR.replace_all(text, "");
    text[..text.floor_char_boundary(MAX_ERROR)].to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn summary(report: &str) -> report::Report {
        let report = Report::parse(report.as_bytes()).unwrap();
        report.summary(Path::new("/nonexistent"), "printed".into())
    }

    #[test]
    fn every_test_has_to_pass() {
        let passed = r#"{"title":"home","ok":true,"tests":[{"results":[{"status":"passed"}]}]}"#;
        let failed = r#"{"title":"pay","ok":false,"tests":[{"results":[{"status":"failed",
            "error":{"message":"\u001b[31mno button\u001b[39m"}}]}]}"#;
        let up = summary(&format!(
            r#"{{"stats":{{"duration":40.5}},"suites":[{{"specs":[{passed}]}}]}}"#
        ));
        assert_eq!((up.status, up.latency_ms), (Status::Up, 40.5));
        assert!(up.output_tail.is_empty());
        let down = summary(&format!(
            r#"{{"suites":[{{"specs":[{passed}],"suites":[{{"specs":[{failed}]}}]}}]}}"#
        ));
        assert_eq!(down.status, Status::Down);
        assert_eq!(down.error_message, "pay: no button");
        assert_eq!(down.output_tail, "printed");
    }

    #[test]
    fn a_script_without_tests_is_down() {
        assert_eq!(summary("{}").error_message, "the script contains no tests");
        let broken = summary(r#"{"errors":[{"message":"Unexpected token"}]}"#);
        assert_eq!(broken.error_message, "Unexpected token");
    }
}
