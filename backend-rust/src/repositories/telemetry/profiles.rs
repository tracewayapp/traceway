//! Profiles and their samples: what a service sent, and what the samples add up to.

use std::collections::{BTreeMap, BTreeSet, HashMap};

use chrono::{DateTime, Duration, Utc};
use serde_json::{Value, json};
use uuid::Uuid;

use super::store::profiles::JOIN;
use crate::{
    db::telemetry,
    error::{Result, internal},
    models::profile::{
        Dimension, Dimensions, Group, Labels, SPARKS, Samples, Selection, Series, Stacks, Totals,
        Type, is_gauge,
    },
    time::stamp,
};

type Time = DateTime<Utc>;

/// Values of a label that are offered to filter by.
const MAX_LABEL_VALUES: usize = 1000;
const TABLE: &str = "profiling_samples s";
const NO_FILTERS: [(&str, &str); 2] = [("", ""); 2];

/// What each service sent of each type. `search` is part of the name of a service.
pub fn grouped(
    db: &telemetry::Connection,
    project: &str,
    (from, to): (Time, Time),
    search: &str,
) -> Result<Vec<Group>> {
    let step = ((to - from).num_seconds() / SPARKS as i64).max(1);
    let first = from.timestamp().div_euclid(step);
    let wanted = search.to_lowercase();
    let sql = format!(
        "SELECT service_name,profile_type,unit,is_gauge,sample_count,total_value,{},profiles.recorded_at
        FROM profiles WHERE project_id=? AND recorded_at BETWEEN ? AND ? ORDER BY profiles.recorded_at",
        telemetry::epoch("recorded_at")
    );
    let args = [project.to_owned(), stamp(from), stamp(to)];
    let mut groups = BTreeMap::new();
    telemetry::collect(db, &sql, args, |row| {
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
    Ok(groups.into_values().collect())
}

/// Reads `columns` of the samples in `from`, the newest first. A filter that is empty is none.
fn read(
    db: &telemetry::Connection,
    project: &str,
    selection: &Selection,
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
        project.to_owned(),
        selection.service_name.clone(),
        selection.kind.clone(),
        stamp(selection.from_date),
        stamp(selection.to_date),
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

/// Reads `columns` of the samples in `from`, the newest first, whatever labels they have.
fn read_samples(
    db: &telemetry::Connection,
    project: &str,
    samples: &Samples,
    columns: &str,
    from: &str,
    each: impl FnMut(&telemetry::Row) -> Result<()>,
) -> Result<()> {
    let filters = [
        ("app_version", samples.app_version.as_str()),
        ("server_name", samples.server_name.as_str()),
    ];
    read(db, project, &samples.of, columns, from, filters, each)
}

/// The labels in a row, which are stored as an object of strings.
fn labels_in(row: &telemetry::Row, column: usize) -> Result<Labels> {
    let labels: Value = row.get(column)?;
    Ok(serde_json::from_value(labels).unwrap_or_default())
}

/// The values of each label that is `allowed`.
pub fn labels(
    db: &telemetry::Connection,
    project: &str,
    selection: &Selection,
    allowed: &BTreeSet<String>,
) -> Result<BTreeMap<String, BTreeSet<String>>> {
    let mut found = BTreeMap::<_, BTreeSet<_>>::new();
    read(
        db,
        project,
        selection,
        "s.labels",
        TABLE,
        NO_FILTERS,
        |row| {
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
        },
    )?;
    Ok(found)
}

pub fn dimensions(
    db: &telemetry::Connection,
    project: &str,
    selection: &Selection,
) -> Result<Dimensions> {
    let columns = "s.app_version,s.server_name";
    let mut found = Dimensions::default();
    read(db, project, selection, columns, TABLE, NO_FILTERS, |row| {
        for (values, column) in [(&mut found.app_versions, 0), (&mut found.server_names, 1)] {
            let value: String = row.get(column)?;
            if !value.is_empty() {
                values.insert(value);
            }
        }
        Ok(())
    })?;
    Ok(found)
}

/// The types of profile a service sent.
pub fn types(
    db: &telemetry::Connection,
    project: &str,
    service: &str,
    (from, to): (Time, Time),
) -> Result<Vec<Type>> {
    let sql = "SELECT type,max(unit),max(is_gauge) FROM profiling_samples
        WHERE project_id=? AND service_name=? AND start_time BETWEEN ? AND ? GROUP BY type ORDER BY type";
    let args = [
        project.to_owned(),
        service.to_owned(),
        stamp(from),
        stamp(to),
    ];
    telemetry::collect(db, sql, args, |row| {
        Ok(Type {
            kind: row.get(0)?,
            unit: row.get(1)?,
            is_gauge: row.get(2)?,
        })
    })
}

/// Adds up the samples of each stack.
pub fn stacks(db: &telemetry::Connection, project: &str, samples: &Samples) -> Result<Stacks> {
    let from = format!(
        "profiling_samples s {JOIN} profiling_stacks st
        ON st.project_id=s.project_id AND st.service_name=s.service_name AND st.stack_hash=s.stack_hash"
    );
    let columns = "s.labels,s.value,s.server_name,s.profile_id,st.stack";
    // A gauge counts what is there now: the last profile of each server.
    let mut latest = HashMap::<String, String>::new();
    let mut stacks = Stacks::new();
    read_samples(db, project, samples, columns, &from, |row| {
        if !samples.have(&labels_in(row, 0)?) {
            return Ok(());
        }
        if samples.is_gauge {
            let profile: String = row.get(3)?;
            let last = latest.entry(row.get(2)?);
            if *last.or_insert_with(|| profile.clone()) != profile {
                return Ok(());
            }
        }
        let frames = serde_json::from_value(row.get::<_, Value>(4)?).map_err(internal)?;
        let total = stacks.entry(frames).or_default();
        *total = total.wrapping_add(row.get(1)?);
        Ok(())
    })?;
    Ok(stacks)
}

/// The samples added up in intervals of `step` seconds, by `dimension` if there is one. What has no
/// value for it is left out.
pub fn totals(
    db: &telemetry::Connection,
    project: &str,
    samples: &Samples,
    dimension: Option<Dimension>,
    step: i64,
) -> Result<BTreeMap<String, Totals>> {
    let columns = format!(
        "s.labels,s.value,{},s.app_version,s.server_name",
        telemetry::epoch("s.start_time")
    );
    let mut totals = BTreeMap::<_, Totals>::new();
    read_samples(db, project, samples, &columns, TABLE, |row| {
        let mut labels = labels_in(row, 0)?;
        if !samples.have(&labels) {
            return Ok(());
        }
        let key = match dimension {
            None => String::new(),
            Some(Dimension::AppVersion) => row.get(3)?,
            Some(Dimension::ServerName) => row.get(4)?,
            Some(Dimension::Label(key)) => labels.remove(key).unwrap_or_default(),
        };
        if dimension.is_some() && key.is_empty() {
            return Ok(());
        }
        let value = row.get::<_, i64>(1)? as f64;
        let interval = row.get::<_, i64>(2)?.div_euclid(step) * step;
        let total = totals.entry(key).or_default();
        total.whole.add(value);
        total.intervals.entry(interval).or_default().add(value);
        Ok(())
    })?;
    Ok(totals)
}

/// What the profiles of an upload have in common.
pub struct Upload<'a> {
    pub project: &'a str,
    /// Where the original is kept, if it is.
    pub key: &'a str,
    pub service: &'a str,
    pub host: &'a str,
    pub version: &'a str,
    pub start: Time,
    /// In nanoseconds.
    pub duration: i64,
}

/// Stores the profiles of an upload: the stacks by their hash, and the samples by type.
pub fn insert(
    tx: &telemetry::Connection,
    upload: Upload,
    stacks: BTreeMap<u64, Vec<String>>,
    series: BTreeMap<String, Series>,
) -> Result<()> {
    let start = stamp(upload.start);
    let end = stamp(upload.start + Duration::nanoseconds(upload.duration));
    for (hash, frames) in stacks {
        tx.prepare_cached(
            "INSERT OR REPLACE INTO profiling_stacks(project_id,service_name,stack_hash,stack,last_seen)
            VALUES(?,?,?,?,?)",
        )?
        .execute(telemetry::params![
            upload.project,
            upload.service,
            hash as i64,
            json!(frames).to_string(),
            end
        ])?;
    }
    let rows = telemetry::Inserts::new(tx);
    for (kind, series) in series {
        let id = Uuid::new_v4().to_string();
        let count = series.samples.len() as i64;
        let gauge = i64::from(is_gauge(&kind));
        let mut sum = 0i64;
        for ((hash, labels), value) in series.samples {
            sum = sum.wrapping_add(value);
            rows.add(
                "profiling_samples",
                "project_id,profile_id,service_name,type,unit,is_gauge,start_time,end_time,stack_hash,value,labels,server_name,app_version",
                telemetry::params![
                    upload.project,
                    id,
                    upload.service,
                    kind,
                    series.unit,
                    gauge,
                    start,
                    end,
                    hash as i64,
                    value,
                    json!(labels).to_string(),
                    upload.host,
                    upload.version
                ],
            )?;
        }
        rows.add(
            "profiles",
            "id,project_id,recorded_at,duration,service_name,profile_type,unit,is_gauge,sample_count,total_value,server_name,app_version,storage_key",
            telemetry::params![
                id,
                upload.project,
                start,
                upload.duration,
                upload.service,
                kind,
                series.unit,
                gauge,
                count,
                sum,
                upload.host,
                upload.version,
                upload.key
            ],
        )?;
    }
    rows.finish()?;
    Ok(())
}
