//! Profiles and their samples: what a service sent, and what the samples add up to.

use std::collections::{BTreeMap, BTreeSet, HashMap};

use chrono::{DateTime, Duration, Utc};
use serde_json::{Value, json};
use uuid::Uuid;

use super::{
    sessions::placeholders,
    store::profiles::{JOIN, LABEL},
};
use crate::{
    db::telemetry,
    error::{Result, internal},
    models::profile::{
        Dimension, Dimensions, Group, Intervals, SPARKS, Samples, Selection, Series, Stacks, Sum,
        Type, is_gauge,
    },
    time::stamp,
};

type Time = DateTime<Utc>;

/// Values of a label that are offered to filter by.
const MAX_LABEL_VALUES: usize = 1000;
/// Stacks of a graph. A page could not show more.
const MAX_STACKS: usize = 50_000;

/// What each service sent of each type. `search` is part of the name of a service.
pub fn grouped(
    db: &telemetry::Connection,
    project: &str,
    (from, to): (Time, Time),
    search: &str,
) -> Result<Vec<Group>> {
    let step = ((to - from).num_seconds() / SPARKS as i64).max(1);
    let first = from.timestamp().div_euclid(step);
    let wanted = search.trim().to_lowercase();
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

/// The condition that the samples `s` of a selection meet, and what it binds.
fn selected(project: &str, selection: &Selection) -> (String, Vec<String>) {
    let condition =
        "s.project_id=? AND s.service_name=? AND s.type=? AND s.start_time BETWEEN ? AND ?";
    let args = vec![
        project.to_owned(),
        selection.service_name.clone(),
        selection.kind.clone(),
        stamp(selection.from_date),
        stamp(selection.to_date),
    ];
    (condition.into(), args)
}

/// The condition that the samples `s` that are drawn meet, and what it binds.
fn drawn(project: &str, samples: &Samples) -> (String, Vec<String>) {
    let (mut condition, mut args) = selected(project, &samples.of);
    for (column, value) in [
        ("app_version", &samples.app_version),
        ("server_name", &samples.server_name),
    ] {
        if !value.is_empty() {
            condition += &format!(" AND s.{column}=?");
            args.push(value.clone());
        }
    }
    for (key, value) in &samples.labels {
        condition += &format!(" AND {LABEL}=?");
        args.extend([key.clone(), value.clone()]);
    }
    (condition, args)
}

/// The values of each label that is `allowed`.
pub fn labels(
    db: &telemetry::Connection,
    project: &str,
    selection: &Selection,
    allowed: &BTreeSet<String>,
) -> Result<BTreeMap<String, Vec<String>>> {
    let (condition, args) = selected(project, selection);
    let sql = format!(
        "SELECT value FROM (SELECT DISTINCT {LABEL} AS value FROM profiling_samples s WHERE {condition}) v
        WHERE value<>'' ORDER BY value LIMIT {MAX_LABEL_VALUES}"
    );
    let mut found = BTreeMap::new();
    for key in allowed {
        let args = [key].into_iter().chain(&args);
        let values: Vec<String> = telemetry::collect(db, &sql, args, |row| Ok(row.get(0)?))?;
        if !values.is_empty() {
            found.insert(key.clone(), values);
        }
    }
    Ok(found)
}

pub fn dimensions(
    db: &telemetry::Connection,
    project: &str,
    selection: &Selection,
) -> Result<Dimensions> {
    let (condition, args) = selected(project, selection);
    let sql = format!(
        "SELECT DISTINCT s.app_version,s.server_name FROM profiling_samples s WHERE {condition}"
    );
    let mut found = Dimensions::default();
    telemetry::collect(db, &sql, args, |row| {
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

/// Adds up the samples of each stack, the biggest `MAX_STACKS` of them.
pub fn stacks(db: &telemetry::Connection, project: &str, samples: &Samples) -> Result<Stacks> {
    let (mut condition, mut args) = drawn(project, samples);
    if samples.is_gauge {
        // A gauge counts what is there now: the last profile of each server.
        condition = format!(
            "{condition} AND s.profile_id IN (SELECT profile_id FROM
                (SELECT profile_id,row_number() OVER (PARTITION BY server_name ORDER BY latest DESC,profile_id) AS place
                FROM (SELECT s.server_name AS server_name,s.profile_id AS profile_id,max(s.start_time) AS latest
                    FROM profiling_samples s WHERE {condition} GROUP BY s.server_name,s.profile_id) p) l
                WHERE place=1)"
        );
        args.extend(args.clone());
    }
    // Sums are read as floats, which cannot overflow.
    let sql = format!(
        "SELECT st.stack,t.total FROM
            (SELECT s.stack_hash AS stack_hash,sum(CAST(s.value AS DOUBLE)) AS total
            FROM profiling_samples s WHERE {condition}
            GROUP BY s.stack_hash ORDER BY total DESC LIMIT {MAX_STACKS}) t
        {JOIN} (SELECT stack_hash,stack FROM profiling_stacks WHERE project_id=? AND service_name=?) st
        ON st.stack_hash=t.stack_hash"
    );
    args.extend([project.to_owned(), samples.of.service_name.clone()]);
    let mut stacks = Stacks::new();
    telemetry::collect(db, &sql, args, |row| {
        let frames = serde_json::from_value(row.get::<_, Value>(0)?).map_err(internal)?;
        let total = stacks.entry(frames).or_default();
        *total = i64::saturating_add(*total, row.get::<_, f64>(1)? as i64);
        Ok(())
    })?;
    Ok(stacks)
}

/// The samples added up in intervals of `step` seconds.
pub fn intervals(
    db: &telemetry::Connection,
    project: &str,
    samples: &Samples,
    step: i64,
) -> Result<Intervals> {
    let (condition, args) = drawn(project, samples);
    let interval = telemetry::bucket_of("s.start_time", step);
    let sql = format!(
        "SELECT {interval} AS bucket,sum(CAST(s.value AS DOUBLE)),count(*)
        FROM profiling_samples s WHERE {condition} GROUP BY bucket"
    );
    let intervals = telemetry::collect(db, &sql, args, |row| Ok((row.get(0)?, sum(row, 1)?)))?;
    Ok(intervals.into_iter().collect())
}

fn sum(row: &telemetry::Row, column: usize) -> Result<Sum> {
    Ok(Sum {
        value: row.get(column)?,
        count: row.get(column + 1)?,
    })
}

/// `intervals` for each of the `limit` biggest values of `dimension`, the biggest first.
pub fn breakdown(
    db: &telemetry::Connection,
    project: &str,
    samples: &Samples,
    dimension: Dimension,
    step: i64,
    limit: i64,
) -> Result<Vec<(String, Intervals)>> {
    let (condition, mut args) = drawn(project, samples);
    let column = match dimension {
        Dimension::AppVersion => "s.app_version",
        Dimension::ServerName => "s.server_name",
        Dimension::Label(key) => {
            args.insert(0, key.to_owned());
            LABEL
        }
    };
    let samples_of = format!(
        "(SELECT {column} AS name,{} AS bucket,CAST(s.value AS DOUBLE) AS amount
        FROM profiling_samples s WHERE {condition}) v",
        telemetry::bucket_of("s.start_time", step)
    );
    let size = if samples.is_gauge { "avg" } else { "sum" };
    let biggest = format!(
        "SELECT name FROM {samples_of} WHERE name<>''
        GROUP BY name ORDER BY {size}(amount) DESC,name LIMIT {limit}"
    );
    let names: Vec<String> = telemetry::collect(db, &biggest, &args, |row| Ok(row.get(0)?))?;
    if names.is_empty() {
        return Ok(vec![]);
    }
    let sql = format!(
        "SELECT name,bucket,sum(amount),count(*) FROM {samples_of} WHERE name IN ({})
        GROUP BY name,bucket",
        placeholders(names.len())
    );
    args.extend(names.clone());
    let mut lines = HashMap::<String, Intervals>::new();
    telemetry::collect(db, &sql, args, |row| {
        let line = lines.entry(row.get(0)?).or_default();
        line.insert(row.get(1)?, sum(row, 2)?);
        Ok(())
    })?;
    let lines = names
        .into_iter()
        .filter_map(|name| lines.remove_entry(&name));
    Ok(lines.collect())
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
