//! What happened around a moment of a session, read back from the logs and spans that carry its id:
//! console lines, navigation, clicks, custom actions and network requests.

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
};
use chrono::Duration;
use serde::Serialize;
use serde_json::{Map, Value};
use uuid::Uuid;

use super::{Time, attribute, window};
use crate::{
    app::App,
    db::telemetry,
    error::{Result, err, validation},
    middleware::extract::Query,
    models::project::Project,
    repositories::telemetry::spans,
    time::stamp,
};

/// Log records and spans that are read of each.
const LIMIT: usize = 2000;

/// Events the SDK sends for its own sake or as measurements.
const SKIPPED: &str = "'session.start','session.end','traceway.session.update','traceway.trigger.fired',\
'traceway.capture.started','traceway.config.applied','traceway.collection.health','browser.web_vital',\
'browser.resource_timing','browser.navigation_timing','browser.long_task','browser.route_timing'";

/// Attributes that every event has, which say nothing about this one.
const COMMON: [&str; 17] = [
    "session.id",
    "event.name",
    "url",
    "path",
    "referrer",
    "userAgent",
    "language",
    "platform",
    "viewport",
    "screen",
    "timezone",
    "traceway.session.started_at",
    "traceway.capture.ids",
    "app.screen.name",
    "app.screen.route",
    "app.screen.previous",
    "app.screen.duration_ms",
];

#[derive(Serialize)]
pub(super) struct Timeline {
    logs: Vec<Line>,
    actions: Vec<Action>,
    /// There is more in the window than was read.
    truncated: bool,
}

/// A line of the console.
#[derive(Serialize)]
#[serde(tag = "type", rename = "log")]
struct Line {
    timestamp: Time,
    level: &'static str,
    message: String,
}

#[derive(Serialize)]
struct Action {
    timestamp: Time,
    #[serde(flatten)]
    kind: Kind,
}

#[derive(Serialize)]
#[serde(
    tag = "type",
    rename_all = "camelCase",
    rename_all_fields = "camelCase"
)]
enum Kind {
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

struct Record {
    at: Time,
    attributes: Attributes,
    severity: i64,
    body: String,
}

struct Attributes(Value);

impl Attributes {
    /// The attribute, or an empty string when there is none.
    fn text(&self, key: &str) -> &str {
        self.0[key].as_str().unwrap_or_default()
    }

    fn get(&self, key: &str) -> Option<String> {
        Some(self.text(key))
            .filter(|text| !text.is_empty())
            .map(str::to_owned)
    }
}

pub(super) fn read(
    State(app): State<Arc<App>>,
    project: Project,
    Path(session): Path<Uuid>,
    query: Query,
) -> Result<Json<Timeline>> {
    let (from, to) = window(&query)?;
    if to - from > Duration::hours(3) {
        return Err(validation("the timeline window can span at most 3 hours"));
    }
    let newest_first = match query.get("anchor").map_or("start", String::as_str) {
        "start" => false,
        "end" => true,
        _ => return Err(err(400, "anchor must be start or end")),
    };
    let order = if newest_first { "DESC" } else { "ASC" };
    let db = app.view(None)?;
    let args = [&project.id, &stamp(from), &stamp(to), &session.to_string()];
    let mut records = records(&db, args, order)?;
    let mut requests = requests(&db, args, order)?;

    // A read that hit the limit says nothing about the rest of the window, so both end there.
    let truncated = records.len() == LIMIT || requests.len() == LIMIT;
    let last_read = [
        records.get(LIMIT - 1).map(|record| record.at),
        requests.get(LIMIT - 1).map(|request| request.timestamp),
    ];
    let last_read = last_read.into_iter().flatten();
    let read = if newest_first {
        records.reverse();
        requests.reverse();
        last_read.max().unwrap_or(from)..=to
    } else {
        from..=last_read.min().unwrap_or(to)
    };
    records.retain(|record| read.contains(&record.at));
    // A retried export stored its spans twice.
    let mut seen = HashSet::new();
    requests.retain(|request| match &request.kind {
        Kind::Network { span_id, .. } => {
            read.contains(&request.timestamp) && seen.insert(span_id.clone())
        }
        _ => true,
    });

    let (logs, mut actions) = told_by(records);
    actions.extend(requests);
    actions.sort_by_key(|action| action.timestamp);
    Ok(Json(Timeline {
        logs,
        actions,
        truncated,
    }))
}

fn records(db: &telemetry::Connection, args: [&String; 4], order: &str) -> Result<Vec<Record>> {
    let sql = format!(
        "SELECT timestamp,log_attributes,severity_number,body FROM log_records
        WHERE project_id=? AND timestamp BETWEEN ? AND ? AND {}=? AND coalesce({},'') NOT IN ({SKIPPED})
        ORDER BY timestamp {order} LIMIT {LIMIT}",
        session_of("log_attributes"),
        attribute("log_attributes", "event.name")
    );
    telemetry::collect(db, &sql, args, |row| {
        Ok(Record {
            at: telemetry::time(row.get(0)?)?,
            attributes: Attributes(row.get(1)?),
            severity: row.get(2)?,
            body: row.get(3)?,
        })
    })
}

/// The requests the client sent.
fn requests(db: &telemetry::Connection, args: [&String; 4], order: &str) -> Result<Vec<Action>> {
    let sql = format!(
        "SELECT start_time_unix_nano,span_attributes,trace_id,span_id,name,duration,status_code FROM spans_v2
        WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND span_kind=3 AND {}=?
        ORDER BY {} {order} LIMIT {LIMIT}",
        session_of("span_attributes"),
        spans::START
    );
    telemetry::collect(db, &sql, args, |row| {
        let attributes = Attributes(row.get(1)?);
        let status_code = attributes.text("http.response.status_code").parse().ok();
        let method = match attributes.get("http.request.method") {
            Some(method) => method,
            None => row.get(4)?,
        };
        let mut error = attributes.get("error.type");
        if error.is_none() && status_code.is_none() && row.get::<_, i64>(6)? == 2 {
            error = Some("failed".to_owned());
        }
        Ok(Action {
            timestamp: spans::started(row, "start_time_unix_nano")?,
            kind: Kind::Network {
                method,
                url: attributes.get("url.full"),
                duration_ms: row.get::<_, i64>(5)? / 1_000_000,
                status_code,
                error,
                trace_id: row.get(2)?,
                span_id: row.get(3)?,
            },
        })
    })
}

/// ClickHouse has a column for it, the embedded stores an index of the expression.
fn session_of(attributes: &str) -> String {
    if cfg!(feature = "pgch") {
        "session_id".to_owned()
    } else {
        attribute(attributes, "session.id")
    }
}

/// The console lines and the actions the log records of a session stand for.
fn told_by(records: Vec<Record>) -> (Vec<Line>, Vec<Action>) {
    let mut lines = Vec::new();
    let mut actions = Vec::new();
    let mut url = None;
    for record in records {
        let fields = &record.attributes;
        let kind = match fields.text("event.name") {
            "" | "browser.console" | "traceway.message" | "exception" => {
                lines.push(line(record));
                continue;
            }
            "browser.navigation" => {
                let from = url.take().or_else(|| fields.get("navigation.from"));
                url = fields.get("url.full");
                Kind::Navigation {
                    action: navigation(fields),
                    from,
                    to: url.clone(),
                    route: fields.get("app.screen.route"),
                }
            }
            "browser.user_action.click" => Kind::Custom {
                category: Some("ui".to_owned()),
                name: Some("click".to_owned()),
                data: clicked(fields),
            },
            "traceway.action" => Kind::Custom {
                category: fields.get("traceway.action.category"),
                name: fields.get("traceway.action.name"),
                data: serde_json::from_str(fields.text("traceway.action.data")).unwrap_or_default(),
            },
            event => Kind::Custom {
                category: Some("event".to_owned()),
                name: Some(event.to_owned()),
                data: own_attributes(&fields.0),
            },
        };
        actions.push(Action {
            timestamp: record.at,
            kind,
        });
    }
    (lines, actions)
}

fn line(record: Record) -> Line {
    let fields = &record.attributes;
    let level = match fields.text("event.name") {
        "exception" => "error",
        "traceway.message" => "info",
        _ => match record.severity {
            17.. => "error",
            13.. => "warn",
            1..=8 => "debug",
            _ => "info",
        },
    };
    let message = if fields.text("event.name") == "exception" {
        exception(fields)
    } else {
        record.body
    };
    Line {
        timestamp: record.at,
        level,
        message,
    }
}

fn exception(fields: &Attributes) -> String {
    let mut message = ["exception.type", "exception.message"]
        .map(|key| fields.text(key).trim())
        .into_iter()
        .filter(|part| !part.is_empty())
        .collect::<Vec<_>>()
        .join(": ");
    if fields.text("app.hang.fatal") == "true" {
        message += " (fatal, the app was terminated)";
    }
    message
}

fn navigation(fields: &Attributes) -> String {
    fields.get("browser.navigation.type").unwrap_or_else(|| {
        let is = |key| fields.text(key) == "true";
        let action = if is("browser.navigation.hash_change") {
            "hash"
        } else if is("browser.navigation.same_document") {
            "push"
        } else {
            "load"
        };
        action.to_owned()
    })
}

/// What was clicked in a page, or tapped in an app.
fn clicked(fields: &Attributes) -> Map<String, Value> {
    [
        ("selector", "browser.css_selector"),
        ("tag", "browser.tag_name"),
        ("id", "app.widget.id"),
        ("text", "app.widget.text"),
        ("label", "app.widget.label"),
        ("screen", "app.screen.name"),
    ]
    .into_iter()
    .filter_map(|(name, key)| Some((name.to_owned(), fields.get(key)?.into())))
    .collect()
}

/// The first attributes an event does not share with all others.
fn own_attributes(fields: &Value) -> Map<String, Value> {
    let mut own: Vec<_> = fields
        .as_object()
        .into_iter()
        .flatten()
        .filter(|(key, _)| !COMMON.contains(&key.as_str()))
        .collect();
    own.sort_by_key(|(key, _)| *key);
    own.into_iter()
        .take(20)
        .map(|(key, value)| (key.clone(), value.clone()))
        .collect()
}
