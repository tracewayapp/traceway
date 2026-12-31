//! How far the move-over of the old trace tables has come, by table and day.

use rusqlite::{Result, params};

use crate::{Connection, db::dialect::time_column};

pub struct Progress {
    pub table: String,
    pub day: String,
    pub state: String,
}

pub fn save(db: &Connection, new: &Progress, rows: i64, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO v2_move_over_days (source_table, day, state, moved_rows, updated_at) VALUES (?, ?, ?, ?, ?)
             ON CONFLICT (source_table, day) DO UPDATE SET state = excluded.state, moved_rows = excluded.moved_rows, updated_at = excluded.updated_at",
        params![new.table, new.day, new.state, rows, time_column(at)],
    )?;
    Ok(())
}

pub fn list(db: &Connection) -> Result<Vec<Progress>> {
    let mut statement = db.prepare("SELECT source_table, day, state FROM v2_move_over_days")?;
    let rows = statement.query_map([], |row| {
        Ok(Progress {
            table: row.get(0)?,
            day: row.get(1)?,
            state: row.get(2)?,
        })
    })?;
    rows.collect()
}
