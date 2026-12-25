//! What happened around a moment of a session.

use chrono::{DateTime, Utc};
use serde::Serialize;
use serde_json::{Map, Value};

type Time = DateTime<Utc>;

#[derive(Serialize)]
pub struct Timeline {
    pub logs: Vec<Line>,
    pub actions: Vec<Action>,
    /// There is more in the window than was read.
    pub truncated: bool,
}

/// A line of the console.
#[derive(Serialize)]
#[serde(tag = "type", rename = "log")]
pub struct Line {
    pub timestamp: Time,
    pub level: &'static str,
    pub message: String,
}

#[derive(Serialize)]
pub struct Action {
    pub timestamp: Time,
    #[serde(flatten)]
    pub kind: Kind,
}

#[derive(Serialize)]
#[serde(
    tag = "type",
    rename_all = "camelCase",
    rename_all_fields = "camelCase"
)]
pub enum Kind {
    Network {
        method: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        url: Option<String>,
        duration_ms: i64,
        #[serde(skip_serializing_if = "Option::is_none")]
        status_code: Option<i64>,
        #[serde(skip_serializing_if = "Option::is_none")]
        error: Option<String>,
        trace_id: String,
        span_id: String,
    },
    Navigation {
        action: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        from: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        to: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        route: Option<String>,
    },
    Custom {
        #[serde(skip_serializing_if = "Option::is_none")]
        category: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        name: Option<String>,
        #[serde(skip_serializing_if = "Map::is_empty")]
        data: Map<String, Value>,
    },
}

/// A log record of the session.
pub struct Record {
    pub at: Time,
    pub attributes: Attributes,
    pub severity: i64,
    pub body: String,
}

pub struct Attributes(pub Value);

impl Attributes {
    /// The attribute, or an empty string when there is none.
    pub fn text(&self, key: &str) -> &str {
        self.0[key].as_str().unwrap_or_default()
    }

    pub fn get(&self, key: &str) -> Option<String> {
        Some(self.text(key))
            .filter(|text| !text.is_empty())
            .map(str::to_owned)
    }
}
