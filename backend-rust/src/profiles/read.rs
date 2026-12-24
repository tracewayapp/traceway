//! What there is to look at: the profiled services, and the types, servers and labels of one.

use std::{
    collections::{BTreeMap, BTreeSet},
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{Json, extract::State};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::{Labels, project};
use crate::{
    account::Project,
    app::App,
    error::{Result, err},
    http::{
        extract::Body,
        page::{Page, Paginated},
    },
    json::or_default,
    telemetry,
    time::stamp,
};

/// Values of a label that are offered to filter by, and how long is spent on finding them.
const MAX_LABEL_VALUES: usize = 1000;
const LABELS_WITHIN: Duration = Duration::from_secs(10);
/// Points of the small chart beside a service.
const SPARKS: usize = 16;
pub(super) const TABLE: &str = "profiling_samples s";
const NO_FILTERS: [(&str, &str); 2] = [("", ""); 2];

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Search {
    #[serde(default)]
    from_date: DateTime<Utc>,
    to_date: DateTime<Utc>,
    pagination: Page,
    #[serde(default)]
    order_by: String,
    #[serde(default)]
    sort_direction: String,
    #[serde(default)]
    search: String,
}

/// The profiles of one type a service sent.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Group {
    service_name: String,
    #[serde(rename = "type")]
    kind: String,
    unit: String,
    is_gauge: bool,
    profile_count: i64,
    sample_count: i64,
    total_value: i64,
    last_seen: DateTime<Utc>,
    sparkline: [i64; SPARKS],
}

pub(super) fn grouped(
    State(app): State<Arc<App>>,
    project: Project,
    Body(search): Body<Search>,
) -> Result<Json<Paginated<Group>>> {
    let page = search.pagination.check()?;
    let step = ((search.to_date - search.from_date).num_seconds() / SPARKS as i64).max(1);
    let first = search.from_date.timestamp().div_euclid(step);
    let wanted = search.search.to_lowercase();
    let sql = format!(
        "SELECT service_name,profile_type,unit,is_gauge,sample_count,total_value,{},profiles.recorded_at
        FROM profiles WHERE project_id=? AND recorded_at BETWEEN ? AND ? ORDER BY profiles.recorded_at",
        telemetry::epoch("recorded_at")
    );
    let args = [project.id, stamp(search.from_date), stamp(search.to_date)];
    let mut groups = BTreeMap::new();
    telemetry::collect(&*app.view(None)?, &sql, args, |row| {
        let service: String = row.get(0)?;
        if !service.to_lowercase().contains(&wanted) {
            return Ok(());
        }
        let kind: String = row.get(1)?;
        let total: i64 = row.get(5)?;
        let seen = telemetry::time(row.get(7)?)?;
        let spark = row.get::<_, i64>(6)?.div_euclid(step) - first;
        let unit = row.get(2)?;
        let is_gauge = row.get(3)?;
        let group = groups
            .entry((service.clone(), kind.clone()))
            .or_insert_with(|| Group {
                service_name: service,
                kind,
                unit,
                is_gauge,
                profile_count: 0,
                sample_count: 0,
                total_value: 0,
                last_seen: seen,
                sparkline: [0; SPARKS],
            });
        group.profile_count += 1;
        group.sample_count += row.get::<_, i64>(4)?;
        group.total_value = group.total_value.wrapping_add(total);
        group.last_seen = seen;
        let spark = &mut group.sparkline[spark.clamp(0, SPARKS as i64 - 1) as usize];
        *spark = spark.wrapping_add(total);
        Ok(())
    })?;
    let mut groups: Vec<_> = groups.into_values().collect();
    groups.sort_by(|a, b| {
        let order = match search.order_by.as_str() {
            "sample_count" => a.sample_count.cmp(&b.sample_count),
            "profile_count" => a.profile_count.cmp(&b.profile_count),
            "last_seen" => a.last_seen.cmp(&b.last_seen),
            _ => a.total_value.cmp(&b.total_value),
        };
        if search.sort_direction == "asc" {
            order
        } else {
            order.reverse()
        }
    });
    let pagination = page.of(groups.len());
    let data = groups.into_iter().skip(page.offset()).take(page.size());
    Ok(Json(Paginated {
        data: data.collect(),
        pagination,
    }))
}

/// The samples of one type from one service.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Selection {
    #[serde(default)]
    from_date: DateTime<Utc>,
    to_date: DateTime<Utc>,
    #[serde(default)]
    pub service_name: String,
    #[serde(default, rename = "type")]
    pub kind: String,
}

/// Those of them that are drawn.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Samples {
    #[serde(flatten)]
    pub of: Selection,
    #[serde(default)]
    pub is_gauge: bool,
    #[serde(default, deserialize_with = "or_default")]
    labels: Labels,
    #[serde(default)]
    app_version: String,
    #[serde(default)]
    server_name: String,
}

impl Selection {
    fn check(&self) -> Result<()> {
        if self.service_name.is_empty() || self.kind.is_empty() {
            return Err(err(400, "serviceName and type are required"));
        }
        Ok(())
    }

    /// Reads `columns` of the samples in `from`, the newest first. A filter that is empty is none.
    fn read(
        &self,
        db: &telemetry::Connection,
        project: String,
        columns: &str,
        from: &str,
        filters: [(&str, &str); 2],
        read: impl FnMut(&telemetry::Row) -> Result<()>,
    ) -> Result<()> {
        let mut sql = format!(
            "SELECT {columns} FROM {from}
            WHERE s.project_id=? AND s.service_name=? AND s.type=? AND s.start_time BETWEEN ? AND ?"
        );
        let mut args = vec![
            project,
            self.service_name.clone(),
            self.kind.clone(),
            stamp(self.from_date),
            stamp(self.to_date),
        ];
        for (column, value) in filters {
            if !value.is_empty() {
                sql += &format!(" AND s.{column}=?");
                args.push(value.to_owned());
            }
        }
        sql += " ORDER BY s.start_time DESC";
        telemetry::collect(db, &sql, args, read)?;
        Ok(())
    }
}

impl Samples {
    pub fn check(&self, app: &App, id: &str) -> Result<()> {
        self.of.check()?;
        let (_, allowed) = project(app, id)?;
        if !self.labels.keys().all(|key| allowed.contains(key)) {
            let message = "label filter key is not in the project's profile label allowlist";
            return Err(err(400, message));
        }
        if [&self.app_version, &self.server_name]
            .iter()
            .any(|name| name.chars().count() > 200)
        {
            let message = "appVersion and serverName must be at most 200 characters";
            return Err(err(400, message));
        }
        Ok(())
    }

    /// Reads `columns` of the samples in `from`, the newest first, whatever labels they have.
    pub fn read(
        &self,
        db: &telemetry::Connection,
        project: String,
        columns: &str,
        from: &str,
        read: impl FnMut(&telemetry::Row) -> Result<()>,
    ) -> Result<()> {
        let filters = [
            ("app_version", self.app_version.as_str()),
            ("server_name", self.server_name.as_str()),
        ];
        self.of.read(db, project, columns, from, filters, read)
    }

    /// Whether a sample has the labels that are asked for.
    pub fn have(&self, labels: &Labels) -> bool {
        self.labels
            .iter()
            .all(|(key, value)| labels.get(key).map_or("", String::as_str) == value)
    }
}

/// The labels in a row, which are stored as an object of strings.
pub(super) fn labels_in(row: &telemetry::Row, column: usize) -> Result<Labels> {
    let labels: Value = row.get(column)?;
    Ok(serde_json::from_value(labels).unwrap_or_default())
}

/// The values of each label, for the service and type that are asked for.
pub(super) fn labels(
    State(app): State<Arc<App>>,
    owner: Project,
    Body(selection): Body<Selection>,
) -> Result<Json<BTreeMap<String, BTreeSet<String>>>> {
    selection.check()?;
    let (_, allowed) = project(&app, &owner.id)?;
    let db = app.view(Some(Instant::now() + LABELS_WITHIN))?;
    let mut found = BTreeMap::<_, BTreeSet<_>>::new();
    selection.read(&db, owner.id, "s.labels", TABLE, NO_FILTERS, |row| {
        for (key, value) in labels_in(row, 0)? {
            if value.is_empty() || !allowed.contains(&key) {
                continue;
            }
            let values = found.entry(key).or_default();
            if values.len() < MAX_LABEL_VALUES {
                values.insert(value);
            }
        }
        Ok(())
    })?;
    Ok(Json(found))
}

#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Dimensions {
    app_versions: BTreeSet<String>,
    server_names: BTreeSet<String>,
}

pub(super) fn dimensions(
    State(app): State<Arc<App>>,
    project: Project,
    Body(selection): Body<Selection>,
) -> Result<Json<Dimensions>> {
    selection.check()?;
    let columns = "s.app_version,s.server_name";
    let mut found = Dimensions::default();
    selection.read(
        &*app.view(None)?,
        project.id,
        columns,
        TABLE,
        NO_FILTERS,
        |row| {
            for (values, column) in [(&mut found.app_versions, 0), (&mut found.server_names, 1)] {
                let value: String = row.get(column)?;
                if !value.is_empty() {
                    values.insert(value);
                }
            }
            Ok(())
        },
    )?;
    Ok(Json(found))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Type {
    #[serde(rename = "type")]
    kind: String,
    unit: String,
    is_gauge: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Service {
    #[serde(default)]
    from_date: DateTime<Utc>,
    to_date: DateTime<Utc>,
    #[serde(default)]
    service_name: String,
}

/// The types of profile a service sent.
pub(super) fn types(
    State(app): State<Arc<App>>,
    project: Project,
    Body(service): Body<Service>,
) -> Result<Json<Vec<Type>>> {
    if service.service_name.is_empty() {
        return Err(err(400, "serviceName is required"));
    }
    let sql = "SELECT type,max(unit),max(is_gauge) FROM profiling_samples
        WHERE project_id=? AND service_name=? AND start_time BETWEEN ? AND ? GROUP BY type ORDER BY type";
    let args = [
        project.id,
        service.service_name,
        stamp(service.from_date),
        stamp(service.to_date),
    ];
    let types = telemetry::collect(&*app.view(None)?, sql, args, |row| {
        Ok(Type {
            kind: row.get(0)?,
            unit: row.get(1)?,
            is_gauge: row.get(2)?,
        })
    })?;
    Ok(Json(types))
}
