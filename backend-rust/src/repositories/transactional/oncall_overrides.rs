//! Overrides: who stands in on a schedule, and when.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection, Row, db::dialect::time_column, models::oncall_schedule::Override,
    time::display_date,
};

fn read(row: &Row) -> Result<Override> {
    Ok(Override {
        id: row.get("id")?,
        schedule_id: row.get("schedule_id")?,
        user_id: row.get("user_id")?,
        start_at: display_date(row.get("start_at")?),
        end_at: display_date(row.get("end_at")?),
        created_by: row.get("created_by")?,
        created_at: display_date(row.get("created_at")?),
    })
}

pub fn list(db: &Connection, schedule: i64) -> Result<Vec<Override>> {
    db.prepare("SELECT * FROM oncall_overrides WHERE schedule_id=? ORDER BY created_at,id")?
        .query_map([schedule], read)?
        .collect()
}

pub fn find(db: &Connection, schedule: i64, id: i64) -> Result<Option<Override>> {
    db.query_row(
        "SELECT * FROM oncall_overrides WHERE schedule_id=? AND id=?",
        [schedule, id],
        read,
    )
    .optional()
}

/// Stores an override and returns its id. `user` stands in from `start` to `end`.
pub fn insert(
    db: &Connection,
    schedule: i64,
    user: i64,
    (start, end): (&str, &str),
    created_by: i64,
    at: &str,
) -> Result<i64> {
    db.query_row(
        "INSERT INTO oncall_overrides(schedule_id,user_id,start_at,end_at,created_by,created_at)
        VALUES(?,?,?,?,?,?) RETURNING id",
        params![
            schedule,
            user,
            time_column(start),
            time_column(end),
            created_by,
            time_column(at)
        ],
        |row| row.get(0),
    )
}

pub fn delete(db: &Connection, id: i64) -> Result<()> {
    db.execute("DELETE FROM oncall_overrides WHERE id=?", [id])?;
    Ok(())
}
