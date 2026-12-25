//! Profiles: what is asked of them, and what they add up to.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use crate::json::or_default;

/// Points of the small chart beside a service.
pub const SPARKS: usize = 16;

pub type Labels = BTreeMap<String, String>;

/// What each stack adds up to, by the names of its functions, the outermost first.
pub type Stacks = BTreeMap<Vec<String>, i64>;

/// The samples of one type from one service.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Selection {
    #[serde(default)]
    pub from_date: DateTime<Utc>,
    pub to_date: DateTime<Utc>,
    #[serde(default)]
    pub service_name: String,
    #[serde(default, rename = "type")]
    pub kind: String,
}

/// Those of them that are drawn.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Samples {
    #[serde(flatten)]
    pub of: Selection,
    #[serde(default)]
    pub is_gauge: bool,
    #[serde(default, deserialize_with = "or_default")]
    pub labels: Labels,
    #[serde(default)]
    pub app_version: String,
    #[serde(default)]
    pub server_name: String,
}

impl Samples {
    /// Whether a sample has the labels that are asked for.
    pub fn have(&self, labels: &Labels) -> bool {
        self.labels
            .iter()
            .all(|(key, value)| labels.get(key).map_or("", String::as_str) == value)
    }
}

/// The profiles of one type a service sent.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Group {
    pub service_name: String,
    #[serde(rename = "type")]
    pub kind: String,
    pub unit: String,
    pub is_gauge: bool,
    pub profile_count: i64,
    pub sample_count: i64,
    pub total_value: i64,
    pub last_seen: DateTime<Utc>,
    pub sparkline: [i64; SPARKS],
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Type {
    #[serde(rename = "type")]
    pub kind: String,
    pub unit: String,
    pub is_gauge: bool,
}

/// The versions and servers that samples came from.
#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Dimensions {
    pub app_versions: BTreeSet<String>,
    pub server_names: BTreeSet<String>,
}

/// A sum of samples and how many they are.
#[derive(Clone, Copy, Default)]
pub struct Sum {
    pub value: f64,
    pub count: usize,
}

impl Sum {
    pub fn add(&mut self, value: f64) {
        self.value += value;
        self.count += 1;
    }

    pub fn mean(self) -> f64 {
        self.value / self.count as f64
    }
}

/// What the samples of one line of a chart add up to.
#[derive(Default)]
pub struct Totals {
    pub whole: Sum,
    /// By the second an interval starts at.
    pub intervals: BTreeMap<i64, Sum>,
}

/// What tells the lines of a chart apart.
pub enum Dimension<'a> {
    AppVersion,
    ServerName,
    Label(&'a str),
}

impl<'a> Dimension<'a> {
    pub fn parse(name: &'a str) -> Option<Self> {
        match name {
            "app_version" => Some(Self::AppVersion),
            "server_name" => Some(Self::ServerName),
            _ => {
                let label = name.strip_prefix("label:").filter(|key| !key.is_empty());
                label.map(Self::Label)
            }
        }
    }
}

/// The samples of one type, by stack and labels.
#[derive(Default)]
pub struct Series {
    pub unit: String,
    pub samples: BTreeMap<(u64, Labels), i64>,
}

/// Whether a type counts what there is at a moment rather than what happened since the last profile.
pub fn is_gauge(kind: &str) -> bool {
    let kind = kind.to_ascii_lowercase();
    matches!(kind.as_str(), "goroutine" | "goroutines" | "threads")
        || ["inuse", "in_use", "live"]
            .iter()
            .any(|word| kind.contains(word))
}
