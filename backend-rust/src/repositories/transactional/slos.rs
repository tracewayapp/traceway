//! Service level objectives.

use rusqlite::{Result, params};

use crate::Connection;

pub fn exists(db: &Connection, project: &str, id: i64) -> Result<bool> {
    db.prepare("SELECT 1 FROM slos WHERE project_id=? AND id=?")?
        .exists(params![project, id])
}
