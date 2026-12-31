//! Saved filters: named sets of filters of a page, which its project shares or one member keeps.

use rusqlite::{OptionalExtension, Result, params};

use crate::{
    Connection, Row,
    db::dialect::time_column,
    models::saved_filter::{ListedFilter, SavedFilter},
    time::display_date,
};

fn read(row: &Row) -> Result<SavedFilter> {
    Ok(SavedFilter {
        id: row.get("id")?,
        project_id: row.get("project_id")?,
        owner_id: row.get("owner_id")?,
        page: row.get("page")?,
        name: row.get("name")?,
        query: row.get("query")?,
        created_by: row.get("created_by")?,
        created_at: display_date(row.get("created_at")?),
        updated_at: display_date(row.get("updated_at")?),
    })
}

/// A filter `user` sees: to anyone else one that is kept private does not exist.
pub fn find(db: &Connection, project: &str, user: i64, id: i64) -> Result<Option<SavedFilter>> {
    db.query_row(
        "SELECT * FROM saved_filters
        WHERE project_id=? AND id=? AND (owner_id IS NULL OR owner_id=?)",
        params![project, id, user],
        read,
    )
    .optional()
}

/// The filters of `page` that `user` sees.
pub fn list(db: &Connection, project: &str, page: &str, user: i64) -> Result<Vec<ListedFilter>> {
    db.prepare(
        "SELECT f.*,u.name AS creator FROM saved_filters f LEFT JOIN users u ON u.id=f.created_by
        WHERE project_id=? AND page=? AND (owner_id IS NULL OR owner_id=?) ORDER BY f.name,f.id",
    )?
    .query_map(params![project, page, user], |row| {
        Ok(ListedFilter {
            filter: read(row)?,
            created_by_name: row.get("creator")?,
        })
    })?
    .collect()
}

/// The names in use on `page` among those of `owner` or the shared ones, other than that of the
/// filter `except`.
pub fn names(
    db: &Connection,
    project: &str,
    page: &str,
    owner: Option<i64>,
    except: Option<i64>,
) -> Result<Vec<String>> {
    // No user has the number 0, which stands for the shared ones.
    db.prepare(
        "SELECT name FROM saved_filters
        WHERE project_id=? AND page=? AND coalesce(owner_id,0)=? AND id<>?",
    )?
    .query_map(
        params![project, page, owner.unwrap_or(0), except.unwrap_or(0)],
        |row| row.get(0),
    )?
    .collect()
}

/// What a new filter consists of.
pub struct NewFilter<'a> {
    pub project: &'a str,
    pub owner: Option<i64>,
    pub page: &'a str,
    pub name: &'a str,
    pub query: &'a str,
    pub created_by: i64,
}

/// Stores a filter and returns its id.
pub fn insert(db: &Connection, new: &NewFilter, at: &str) -> Result<i64> {
    db.query_row(
        "INSERT INTO saved_filters(project_id,owner_id,page,name,query,created_by,created_at,updated_at)
        VALUES (?,?,?,?,?,?,?,?) RETURNING id",
        params![new.project, new.owner, new.page, new.name, new.query, new.created_by, time_column(at), time_column(at)],
        |row| row.get(0),
    )
}

pub fn update(
    db: &Connection,
    project: &str,
    id: i64,
    name: &str,
    query: &str,
    at: &str,
) -> Result<()> {
    db.execute(
        "UPDATE saved_filters SET name=?,query=?,updated_at=? WHERE project_id=? AND id=?",
        params![name, query, time_column(at), project, id],
    )?;
    Ok(())
}

pub fn delete(db: &Connection, project: &str, id: i64) -> Result<()> {
    db.execute(
        "DELETE FROM saved_filters WHERE project_id=? AND id=?",
        params![project, id],
    )?;
    Ok(())
}
