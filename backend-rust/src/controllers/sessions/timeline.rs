//! What happened around a moment of a session, read back from the logs and spans that carry its id:
//! console lines, navigation, clicks, custom actions and network requests.

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
};
use chrono::Duration;
use serde_json::{Map, Value};
use uuid::Uuid;

use super::window;
use crate::{
    app::App,
    error::{Result, err, validation},
    middleware::extract::Query,
    models::{
        project::Project,
        session_timeline::{Action, Attributes, Kind, Line, Record, Timeline},
    },
    repositories::telemetry::session_timeline::{self, LIMIT},
    time::stamp,
};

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
    let mut records = session_timeline::records(&db, args, order)?;
    let mut requests = session_timeline::requests(&db, args, order)?;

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
        Kind::Network {
            trace_id, span_id, ..
        } => read.contains(&request.timestamp) && seen.insert((trace_id.clone(), span_id.clone())),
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
