//! Service level objectives.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection, Row,
    db::dialect::time_column,
    models::{
        sli::Sli,
        slo::{Numbers, Objective, Progress, Settings, Slo, instant, seconds},
    },
    time::{display_date, stamp},
};

fn read(row: &Row) -> Result<Slo> {
    let time = |column: &str| {
        row.get::<_, Option<String>>(column)
            .map(|at| at.map(display_date))
    };
    Ok(Slo {
        id: row.get("id")?,
        project_id: row.get("project_id")?,
        name: row.get("name")?,
        description: row.get("description")?,
        sli_kind: Sli::kind_of(row.get("sli_kind")?),
        sli_config: row.get("sli_config")?,
        target_percent: row.get("target_percent")?,
        window_days: row.get("window_days")?,
        bucket_minutes: row.get("bucket_minutes")?,
        enabled: row.get("enabled")?,
        status: row.get("status")?,
        current_sli: row.get("current_sli")?,
        budget_remaining: row.get("budget_remaining")?,
        burn_rate_1h: row.get("burn_rate_1h")?,
        burn_rate_6h: row.get("burn_rate_6h")?,
        computed_at: time("computed_at")?,
        history_from: time("history_from")?,
        last_bucket_at: time("last_bucket_at")?,
        sli_since: time("sli_since")?,
        revision: row.get("revision")?,
        created_by: row.get("created_by")?,
        created_at: time("created_at")?,
        updated_at: time("updated_at")?,
    })
}

fn read_objective(row: &Row) -> Result<Objective> {
    let time = |column: &str| {
        row.get::<_, Option<String>>(column)
            .map(|at| seconds(&at.map(display_date)))
    };
    Ok(Objective {
        slo: read(row)?,
        gap: time("gap_from")?.zip(time("gap_to")?),
    })
}

pub fn find(db: &Connection, project: &str, id: i64) -> Result<Option<Slo>> {
    db.query_row(
        "SELECT * FROM slos WHERE project_id=? AND id=?",
        params![project, id],
        read,
    )
    .optional()
}

pub fn exists(db: &Connection, project: &str, id: i64) -> Result<bool> {
    db.prepare("SELECT 1 FROM slos WHERE project_id=? AND id=?")?
        .exists(params![project, id])
}

pub fn list(db: &Connection, project: &str) -> Result<Vec<Slo>> {
    db.prepare("SELECT * FROM slos WHERE project_id=? ORDER BY name,id")?
        .query_map([project], read)?
        .collect()
}

/// The objectives the worker computes, of every project.
pub fn enabled(db: &Connection) -> Result<Vec<Objective>> {
    db.prepare("SELECT * FROM slos WHERE enabled=true")?
        .query_map([], read_objective)?
        .collect()
}

pub fn breached(db: &Connection, project: &str) -> Result<i64> {
    db.query_row(
        "SELECT COUNT(*) FROM slos WHERE project_id=? AND enabled=true AND status='breached'",
        [project],
        |row| row.get(0),
    )
}

pub fn insert(
    tx: &Connection,
    project: &str,
    settings: &Settings,
    user: i64,
    at: &str,
) -> Result<i64> {
    tx.query_row(
        "INSERT INTO slos(project_id,name,description,sli_kind,sli_config,target_percent,window_days,
            bucket_minutes,enabled,created_by,sli_since,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id",
        params![
            project,
            settings.name,
            settings.description,
            settings.sli_kind,
            settings.sli_config,
            settings.target_percent,
            settings.window_days,
            settings.bucket_minutes,
            settings.enabled,
            user,
            time_column(at),
            time_column(at),
            time_column(at)
        ],
        |row| row.get(0),
    )
}

pub fn update(
    tx: &Connection,
    project: &str,
    id: i64,
    settings: &Settings,
    at: &str,
) -> Result<()> {
    tx.execute(
        "UPDATE slos SET name=?,description=?,sli_kind=?,sli_config=?,target_percent=?,window_days=?,
            bucket_minutes=?,enabled=?,updated_at=?,revision=revision+1
        WHERE project_id=? AND id=?",
        params![
            settings.name,
            settings.description,
            settings.sli_kind,
            settings.sli_config,
            settings.target_percent,
            settings.window_days,
            settings.bucket_minutes,
            settings.enabled,
            time_column(at),
            project,
            id
        ],
    )?;
    Ok(())
}

/// Forgets the numbers of an objective whose indicator changed.
pub fn reset(tx: &Connection, id: i64, at: &str) -> Result<()> {
    tx.execute(
        "UPDATE slos SET status='no_data',current_sli=NULL,budget_remaining=NULL,burn_rate_1h=NULL,
            burn_rate_6h=NULL,computed_at=NULL,history_from=NULL,last_bucket_at=NULL,gap_from=NULL,
            gap_to=NULL,sli_since=? WHERE id=?",
        params![time_column(at), id],
    )?;
    Ok(())
}

pub fn delete(tx: &Connection, project: &str, id: i64) -> Result<()> {
    tx.execute(
        "DELETE FROM slos WHERE project_id=? AND id=?",
        params![project, id],
    )?;
    Ok(())
}

/// Whether the objective is still the one that was read, and enabled.
pub fn is_current(db: &Connection, slo: &Slo) -> Result<bool> {
    db.prepare("SELECT 1 FROM slos WHERE id=? AND revision=? AND enabled=true")?
        .exists(params![slo.id, slo.revision])
}

/// Stores the numbers of an objective, unless it changed since it was read.
pub fn publish(
    db: &Connection,
    slo: &Slo,
    numbers: &Numbers,
    progress: &Progress,
    at: &str,
) -> Result<()> {
    let time = |at: i64| time_column(&stamp(instant(at)));
    db.execute(
        "UPDATE slos SET status=?,current_sli=?,budget_remaining=?,burn_rate_1h=?,burn_rate_6h=?,
            computed_at=?,history_from=?,last_bucket_at=?,gap_from=?,gap_to=?
        WHERE id=? AND revision=? AND enabled=true",
        params![
            numbers.status,
            numbers.sli.map(|sli| 100. * sli),
            numbers.budget_remaining,
            numbers.burn_rate_1h,
            numbers.burn_rate_6h,
            time_column(at),
            time(progress.history),
            time(progress.to),
            progress.gap.map(|gap| time(gap.0)),
            progress.gap.map(|gap| time(gap.1)),
            slo.id,
            slo.revision
        ],
    )?;
    Ok(())
}
