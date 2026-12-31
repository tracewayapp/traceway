//! The registry of metrics: the type, the unit and the description of each one a project reports.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection,
    db::dialect::time_column,
    models::metric::{Registered, Registry},
    time::{display_date, now},
};

/// The type and the unit of each metric of a project that is registered.
pub fn list(db: &Connection, project: &str) -> Result<Registry> {
    let sql = "SELECT name,metric_type,coalesce(unit,'') FROM metric_registry WHERE project_id=?";
    let mut statement = db.prepare_cached(sql)?;
    let metrics = statement.query_map([project], |row| {
        Ok((row.get(0)?, (row.get(1)?, row.get(2)?)))
    })?;
    metrics.collect()
}

/// What a project says of a metric.
pub struct Described {
    pub name: String,
    pub kind: String,
    pub unit: String,
    pub help: String,
}

pub fn described(db: &Connection, project: &str) -> Result<Vec<Described>> {
    db.prepare_cached(
        "SELECT name,metric_type,COALESCE(unit,'') AS unit,COALESCE(description,'') AS help
            FROM metric_registry WHERE project_id=?",
    )?
    .query_map([project], |row| {
        Ok(Described {
            kind: row.get("metric_type")?,
            help: row.get("help")?,
            unit: row.get("unit")?,
            name: row.get("name")?,
        })
    })?
    .collect()
}

/// What to change of a metric. An empty type or unit leaves it as it is.
pub struct Change<'a> {
    pub kind: &'a str,
    pub unit: &'a str,
    pub description: &'a str,
}

pub fn update(
    db: &Connection,
    project: &str,
    name: &str,
    change: &Change,
) -> Result<Option<Registered>> {
    // A distribution stays one: how it is stored does not change.
    let sql = "UPDATE metric_registry SET
            metric_type=CASE WHEN metric_type='histogram' OR ?='' THEN metric_type ELSE ? END,
            unit=coalesce(nullif(?,''),unit),description=?
        WHERE project_id=? AND name=? RETURNING id,metric_type,unit,created_at";
    let args = params![
        change.kind,
        change.kind,
        change.unit,
        change.description,
        project,
        name
    ];
    let registered = db.query_row(sql, args, |row| {
        Ok(Registered {
            id: row.get(0)?,
            project_id: project.to_owned(),
            name: name.to_owned(),
            metric_type: row.get(1)?,
            unit: row.get::<_, Option<String>>(2)?.unwrap_or_default(),
            description: change.description.to_owned(),
            created_at: display_date(row.get(3)?),
        })
    });
    registered.optional()
}

/// Adds a metric, or corrects one that is known as a gauge and turns out to be a distribution.
pub fn register(db: &Connection, project: &str, name: &str, kind: &str, unit: &str) -> Result<()> {
    db.execute(
        "INSERT INTO metric_registry(project_id,name,metric_type,unit,created_at) VALUES(?,?,?,?,?)
            ON CONFLICT(project_id,name) DO UPDATE SET metric_type=excluded.metric_type
            WHERE metric_registry.metric_type='gauge' AND excluded.metric_type='histogram'",
        params![project, name, kind, unit, time_column(&now())],
    )?;
    Ok(())
}

/// Adds a metric unless its name is known.
pub fn add(db: &Connection, project: &str, name: &str, kind: &str, unit: &str) -> Result<()> {
    db.execute(
                "INSERT INTO metric_registry(project_id,name,metric_type,unit,created_at) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING",
        params![project, name, kind, unit, time_column(&now())],
    )?;
    Ok(())
}
