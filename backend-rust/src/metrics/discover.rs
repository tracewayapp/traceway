//! Which metrics a project reports, and the tags they come with.

use std::{
    collections::{BTreeMap, BTreeSet},
    sync::Arc,
};

use axum::{Json, extract::State};
use chrono::{DateTime, TimeDelta, Utc};
use serde::Serialize;
use serde_json::{Value, json};

use super::{histogram, registry, validate};
use crate::{
    account::Project,
    app::App,
    auth::Identity,
    date,
    error::{Result, err},
    http::extract::Query,
    monitoring, stamp, telemetry,
};

/// Projects of an organization that are looked into.
const MAX_PROJECTS: usize = 25;

type Range = (DateTime<Utc>, DateTime<Utc>);

fn last_week() -> Range {
    let now = Utc::now();
    (now - TimeDelta::days(7), now)
}

/// The range a request names. A bound that is missing or no time is the last week's.
fn range(query: &Query) -> Result<Range> {
    let (from, to) = last_week();
    let from = date(query.text("from")).unwrap_or(from);
    let to = date(query.text("to")).unwrap_or(to);
    validate(from, to)?;
    Ok((from, to))
}

/// The tags of the metrics a store has, by the name of the metric.
type Tags = BTreeMap<String, BTreeSet<String>>;

fn stored(
    db: &telemetry::Connection,
    project: &str,
    table: &str,
    tags: &str,
    (from, to): Range,
) -> Result<Tags> {
    let within = "WHERE project_id=? AND recorded_at BETWEEN ? AND ?";
    let sql = if cfg!(feature = "pgch") {
        format!(
            "SELECT name,groupUniqArrayArray(mapKeys({tags})) FROM {table} {within} GROUP BY name"
        )
    } else {
        format!("SELECT DISTINCT name,{tags} FROM {table} {within}")
    };
    let args = [project.to_owned(), stamp(from), stamp(to)];
    let mut found = Tags::new();
    telemetry::collect(db, &sql, args, |row| {
        let keys = match row.get(1)? {
            Value::Object(tags) => tags.into_iter().map(|(key, _)| key).collect(),
            keys => serde_json::from_value(keys).unwrap_or_else(|_| Vec::new()),
        };
        found.entry(row.get(0)?).or_default().extend(keys);
        Ok(())
    })?;
    Ok(found)
}

fn points(db: &telemetry::Connection, project: &str, range: Range) -> Result<Tags> {
    stored(db, project, "metric_points", "tags", range)
}

fn distributions(db: &telemetry::Connection, project: &str, (from, to): Range) -> Result<Tags> {
    let (table, from) = histogram::discovery(from);
    stored(db, project, table, &histogram::DIMENSIONS, (from, to))
}

/// The values of a tag, in one metric or in all.
fn values(
    db: &telemetry::Connection,
    project: &str,
    metric: Option<&str>,
    tag: &str,
    (from, to): Range,
) -> Result<BTreeSet<String>> {
    let (table, start) = histogram::discovery(from);
    let mut values = BTreeSet::new();
    for (table, tags, from) in [
        ("metric_points", "tags", from),
        (table, histogram::DIMENSIONS.as_str(), start),
    ] {
        let mut args = vec![
            format!("$.{}", json!(tag)),
            project.to_owned(),
            stamp(from),
            stamp(to),
        ];
        args.extend(metric.map(str::to_owned));
        let of_metric = metric.map_or("", |_| " AND name=?");
        let sql = format!(
            "SELECT DISTINCT {} FROM (SELECT {tags} AS found FROM {table}
                WHERE project_id=? AND recorded_at BETWEEN ? AND ?{of_metric}) AS metrics",
            telemetry::json_string("found")
        );
        let stored =
            telemetry::collect(db, &sql, args, |row| Ok(row.get::<_, Option<String>>(0)?))?;
        values.extend(stored.into_iter().flatten().filter(|v| !v.is_empty()));
    }
    Ok(values)
}

#[derive(Serialize)]
pub(super) struct Metrics {
    metrics: Vec<Metric>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Metric {
    name: String,
    tag_keys: BTreeSet<String>,
    #[serde(skip_serializing_if = "String::is_empty")]
    metric_type: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    unit: String,
}

pub(super) fn metrics(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
) -> Result<Json<Metrics>> {
    let range = range(&query)?;
    let mut registry = registry(&app, &project.id)?;
    let db = app.view(None)?;
    let _failing = monitoring::error_context("failed to discover metrics");
    let _discovering = monitoring::span("discover metrics");
    let points = points(&db, &project.id, range)?;
    let distributions = distributions(&db, &project.id, range)?;
    let points = points.into_iter().map(|(name, keys)| (name, (keys, "")));
    let mut metrics: BTreeMap<_, _> = points.collect();
    // What is stored as a distribution is read as one.
    let distributions = distributions.into_iter();
    metrics.extend(distributions.map(|(name, keys)| (name, (keys, "histogram"))));
    let metrics = metrics.into_iter().map(|(name, (tag_keys, stored))| {
        let (metric_type, unit) = registry
            .remove(&name)
            .unwrap_or_else(|| (stored.to_owned(), String::new()));
        Metric {
            name,
            tag_keys,
            metric_type,
            unit,
        }
    });
    Ok(Json(Metrics {
        metrics: metrics.collect(),
    }))
}

pub(super) fn instances(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
) -> Result<Json<Value>> {
    let range = range(&query)?;
    let db = app.view(None)?;
    let _failing = monitoring::error_context("failed to discover instances");
    let _discovering = monitoring::span("discover instances");
    let instances = values(&db, &project.id, None, "server_name", range)?;
    Ok(Json(json!({"instances": instances})))
}

pub(super) fn tags(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
) -> Result<Json<Value>> {
    let (name, key) = (query.text("name"), query.text("key"));
    if name.is_empty() || key.is_empty() {
        return Err(err(400, "name and key query params are required"));
    }
    let db = app.view(None)?;
    let _failing = monitoring::error_context("failed to discover tag values");
    let _discovering = monitoring::span(&format!("discover tag values: {name}.{key}"));
    let values = values(&db, &project.id, Some(name), key, last_week())?;
    Ok(Json(json!({"values": values})))
}

#[derive(Serialize)]
pub(super) struct Shared {
    metrics: Vec<SharedMetric>,
    /// Whether the organization has more projects than were looked into.
    truncated: bool,
}

#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
struct SharedMetric {
    name: String,
    tag_keys: BTreeSet<String>,
    project_ids: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    metric_type: Option<&'static str>,
}

/// The metrics of all projects of an organization.
pub(super) fn organization(
    State(app): State<Arc<App>>,
    user: Identity,
    query: Query,
) -> Result<Json<Shared>> {
    let organization = query.text("organizationId").parse::<i64>();
    let organization =
        organization.map_err(|_| err(400, "organizationId query param is required"))?;
    let mut projects = {
        let db = app.read()?;
        let member = "SELECT 1 FROM organization_users WHERE organization_id=? AND user_id=?";
        if !db.prepare(member)?.exists([organization, user.id])? {
            return Err(err(404, "Organization not found"));
        }
        let sql = format!(
            "SELECT id FROM projects WHERE organization_id=? ORDER BY created_at LIMIT {}",
            MAX_PROJECTS + 1
        );
        let mut statement = db.prepare(&sql)?;
        let ids = statement.query_map([organization], |row| row.get::<_, String>(0))?;
        ids.collect::<rusqlite::Result<Vec<_>>>()?
    };
    let range = range(&query)?;
    let truncated = projects.len() > MAX_PROJECTS;
    projects.truncate(MAX_PROJECTS);
    let db = app.view(None)?;
    let mut metrics = BTreeMap::<String, SharedMetric>::new();
    for project in projects {
        let _discovering = monitoring::span(&format!("discover metrics: project {project}"));
        for (found, kind, metric_type) in [
            (points(&db, &project, range), "", None),
            (
                distributions(&db, &project, range),
                "distribution ",
                Some("histogram"),
            ),
        ] {
            let found = found.unwrap_or_else(|e| {
                let context = format!("failed to discover {kind}metrics for project {project}");
                monitoring::capture_error(&context, &e.message());
                Tags::new()
            });
            for (name, keys) in found {
                let metric = metrics.entry(name.clone()).or_default();
                metric.name = name;
                metric.tag_keys.extend(keys);
                metric.metric_type = metric_type.or(metric.metric_type);
                if metric.project_ids.last() != Some(&project) {
                    metric.project_ids.push(project.clone());
                }
            }
        }
    }
    Ok(Json(Shared {
        metrics: metrics.into_values().collect(),
        truncated,
    }))
}
