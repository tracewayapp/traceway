//! Giving the space of deleted rows back in SQLite.

use crate::{
    db::telemetry,
    repositories::telemetry::expiry::{PAGES, Vacuum},
};

/// Whether the store deletes old rows itself.
pub const IN_STORE: bool = false;
/// The variable that says how long this store keeps rows, before `SQLITE_RETENTION_DAYS` does.
pub const SETTING: Option<&str> = None;
/// Moves pages of deleted rows out of the file.
pub const VACUUM: Option<Vacuum> = Some(vacuum);
const RECLAIM: &str = "PRAGMA optimize;PRAGMA wal_checkpoint(TRUNCATE)";

/// Gives the space of deleted rows back.
pub fn reclaim(db: &telemetry::Connection) -> telemetry::Result<()> {
    db.execute_batch(RECLAIM)
}

/// Frees up to `PAGES` pages and answers how many.
fn vacuum(db: &telemetry::Connection) -> telemetry::Result<usize> {
    let mut statement = db.prepare(&format!("PRAGMA incremental_vacuum({PAGES})"))?;
    // Every row it answers is one freed page: reading fewer frees fewer.
    let mut rows = statement.query([])?;
    let mut freed = 0;
    while rows.next()?.is_some() {
        freed += 1;
    }
    Ok(freed)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn deleted_rows_leave_the_file() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("a.db");
        let db = telemetry::open(path.to_str().unwrap()).unwrap();
        let fill = "CREATE TABLE filling(text);
            WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<3000)
            INSERT INTO filling SELECT hex(zeroblob(4000)) FROM n;";
        db.execute_batch(fill).unwrap();
        db.execute_batch("PRAGMA wal_checkpoint(TRUNCATE)").unwrap();
        let size = || {
            let file = dir.path().join("a_telemetry.db");
            file.metadata().unwrap().len()
        };
        let full = size();
        db.execute_batch("DELETE FROM filling").unwrap();
        let mut passes = 0;
        while vacuum(&db).unwrap() == PAGES {
            passes += 1;
        }
        db.execute_batch(RECLAIM).unwrap();
        assert!(passes >= 5, "{passes}");
        assert!(size() < full / 10, "{} of {full}", size());
    }
}
