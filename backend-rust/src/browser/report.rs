use std::time::Duration;

use base64::{Engine, engine::general_purpose::STANDARD};
use serde::{Deserialize, Deserializer, Serialize, Serializer};

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Status {
    Up,
    Down,
    #[default]
    #[serde(other)]
    Unknown,
}

impl Status {
    pub fn name(self) -> &'static str {
        match self {
            Self::Up => "up",
            Self::Down => "down",
            Self::Unknown => "",
        }
    }
}

/// How a script ended, as a runner tells its server.
#[derive(Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Report {
    pub status: Status,
    pub latency_ms: f64,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub error_message: String,
    /// A PNG of the page at the first failure.
    #[serde(
        rename = "screenshotBase64",
        with = "base64_text",
        skip_serializing_if = "Vec::is_empty"
    )]
    pub screenshot: Vec<u8>,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub output_tail: String,
}

impl Report {
    pub(super) fn down(error_message: String, output_tail: String) -> Self {
        Self {
            status: Status::Down,
            error_message,
            output_tail,
            ..Self::default()
        }
    }

    pub fn not_started(error: &anyhow::Error, took: Duration) -> Self {
        Self {
            latency_ms: took.as_secs_f64() * 1000.,
            ..Self::down(
                format!("browser run failed to start: {error}"),
                String::new(),
            )
        }
    }
}

mod base64_text {
    use super::*;

    pub fn serialize<S: Serializer>(bytes: &[u8], serializer: S) -> Result<S::Ok, S::Error> {
        serializer.serialize_str(&STANDARD.encode(bytes))
    }

    /// A screenshot that cannot be read costs the picture and not the result.
    pub fn deserialize<'de, D: Deserializer<'de>>(deserializer: D) -> Result<Vec<u8>, D::Error> {
        let text = Option::<String>::deserialize(deserializer)?.unwrap_or_default();
        Ok(STANDARD.decode(text).unwrap_or_default())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn a_report_reads_what_it_wrote() {
        let report = Report {
            latency_ms: 12.5,
            screenshot: vec![1, 2, 3],
            ..Report::down("no button".into(), String::new())
        };
        let written = serde_json::to_value(&report).unwrap();
        assert_eq!(
            written,
            json!({"status": "down", "latencyMs": 12.5, "errorMessage": "no button", "screenshotBase64": "AQID"})
        );
        let read: Report = serde_json::from_value(written).unwrap();
        assert_eq!(read.screenshot, [1, 2, 3]);
        let odd: Report =
            serde_json::from_value(json!({"status": "late", "screenshotBase64": "?"})).unwrap();
        assert_eq!((odd.status, odd.screenshot.len()), (Status::Unknown, 0));
    }
}
