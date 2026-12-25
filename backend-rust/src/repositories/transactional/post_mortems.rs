//! Post-mortems, and the log of who changed what in them.

use rusqlite::{OptionalExtension, ToSql, params};

use crate::{
    Connection, Row,
    db::dialect::time_column,
    error::{Result, internal},
    json::canonical,
    models::{
        page::Page,
        post_mortem::{Authors, Event, PostMortem, PostMortemFilter},
    },
    time::display_date,
};

const FROM: &str = "FROM post_mortems m LEFT JOIN users u ON m.created_by=u.id
    LEFT JOIN users v ON m.updated_by=v.id";
const COLUMNS: &str = "m.id,m.organization_id,m.project_id,m.incident_id,m.title,m.tags,
    m.created_by,m.updated_by,m.created_at,m.updated_at,u.name AS creator,v.name AS editor";

/// A stored list of texts.
fn texts(row: &Row, column: &str) -> rusqlite::Result<Vec<String>> {
    let stored: String = row.get(column)?;
    Ok(serde_json::from_str(&stored).unwrap_or_default())
}

fn read(row: &Row) -> rusqlite::Result<PostMortem> {
    Ok(PostMortem {
        id: row.get("id")?,
        organization_id: row.get("organization_id")?,
        project_id: row.get("project_id")?,
        incident_id: row.get("incident_id")?,
        title: row.get("title")?,
        content_md: None,
        tags: texts(row, "tags")?,
        created_by: row.get("created_by")?,
        updated_by: row.get("updated_by")?,
        created_at: display_date(row.get("created_at")?),
        updated_at: display_date(row.get("updated_at")?),
        authors: Some(Authors {
            created_by_name: row.get("creator")?,
            updated_by_name: row.get("editor")?,
        }),
    })
}

pub fn find(db: &Connection, project: &str, id: i64) -> Result<Option<PostMortem>> {
    Ok(db
        .query_row(
            &format!("SELECT {COLUMNS},m.content_md {FROM} WHERE m.project_id=? AND m.id=?"),
            params![project, id],
            |row| {
                Ok(PostMortem {
                    content_md: Some(row.get("content_md")?),
                    ..read(row)?
                })
            },
        )
        .optional()?)
}

/// A pattern for text that contains `text`.
fn containing(text: &str) -> String {
    let escaped = text
        .replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_");
    format!("%{escaped}%")
}

/// The rows a list asks for, as a condition and its parameters.
fn condition(project: &str, filter: &PostMortemFilter) -> Result<(String, Vec<String>)> {
    let stored = |text: &str| canonical(&text).map_err(internal);
    let mut condition = String::from("m.project_id=?1");
    let mut parameters = vec![project.to_owned()];
    let search = filter.search.trim().to_lowercase();
    if !search.is_empty() {
        parameters.push(containing(&search));
        parameters.push(containing(stored(&search)?.trim_matches('"')));
        condition += r" AND (lower(m.title) LIKE ?2 ESCAPE '\'
            OR lower(m.content_md) LIKE ?2 ESCAPE '\' OR lower(m.tags) LIKE ?3 ESCAPE '\')";
    }
    for tag in &filter.tags {
        let tag = tag.trim().to_lowercase();
        if !tag.is_empty() {
            parameters.push(containing(&stored(&tag)?));
            let number = parameters.len();
            condition += &format!(r" AND m.tags LIKE ?{number} ESCAPE '\'");
        }
    }
    Ok((condition, parameters))
}

/// A page of the post-mortems that match `filter`, and how many there are.
pub fn list(
    db: &Connection,
    project: &str,
    filter: &PostMortemFilter,
    page: Page,
) -> Result<(Vec<PostMortem>, usize)> {
    let (condition, parameters) = condition(project, filter)?;
    let parameters: Vec<&dyn ToSql> = parameters.iter().map(|p| p as _).collect();
    let data = db
        .prepare(&format!(
            "SELECT {COLUMNS} {FROM} WHERE {condition} ORDER BY m.updated_at DESC,m.id DESC
            LIMIT {} OFFSET {}",
            page.size(),
            page.offset()
        ))?
        .query_map(parameters.as_slice(), read)?
        .collect::<rusqlite::Result<_>>()?;
    let total: i64 = db.query_row(
        &format!("SELECT count(*) FROM post_mortems m WHERE {condition}"),
        parameters.as_slice(),
        |row| row.get(0),
    )?;
    Ok((data, total as usize))
}

/// Who created and changed a post-mortem, from the last change.
pub fn events(db: &Connection, project: &str, id: i64) -> Result<Vec<Event>> {
    Ok(db
        .prepare(
            "SELECT e.id,e.user_id,e.action,e.changes,e.created_at,u.name FROM post_mortem_events e
            JOIN post_mortems m ON m.id=e.post_mortem_id LEFT JOIN users u ON u.id=e.user_id
            WHERE e.post_mortem_id=? AND m.project_id=?
            ORDER BY e.created_at DESC,e.id DESC LIMIT 200",
        )?
        .query_map(params![id, project], |row| {
            Ok(Event {
                id: row.get("id")?,
                post_mortem_id: id,
                user_id: row.get("user_id")?,
                action: row.get("action")?,
                changes: texts(row, "changes")?,
                created_at: display_date(row.get("created_at")?),
                user_name: row.get("name")?,
            })
        })?
        .collect::<rusqlite::Result<_>>()?)
}

/// Whether an incident has a post-mortem other than `own`.
pub fn incident_taken(db: &Connection, incident: i64, own: Option<i64>) -> Result<bool> {
    Ok(db
        .prepare("SELECT 1 FROM post_mortems WHERE incident_id=? AND id<>?")?
        .exists([incident, own.unwrap_or(-1)])?)
}

pub fn record(
    db: &Connection,
    id: i64,
    user: i64,
    action: &str,
    changes: &[&str],
    at: &str,
) -> Result<()> {
    let changes = canonical(&changes).map_err(internal)?;
    db.execute(
        "INSERT INTO post_mortem_events(post_mortem_id,user_id,action,changes,created_at)
        VALUES(?,?,?,?,?)",
        params![id, user, action, changes, time_column(at)],
    )?;
    Ok(())
}

/// What its members write in a post-mortem.
pub struct Content<'a> {
    pub title: &'a str,
    pub content_md: &'a str,
    pub tags: &'a [String],
    pub incident_id: Option<i64>,
}

impl Content<'_> {
    fn stored_tags(&self) -> Result<String> {
        canonical(&self.tags).map_err(internal)
    }
}

/// Stores a post-mortem and returns its id.
pub fn insert(
    db: &Connection,
    (org, project): (i64, &str),
    content: &Content,
    user: i64,
    at: &str,
) -> Result<i64> {
    Ok(db.query_row(
        "INSERT INTO post_mortems(organization_id,project_id,title,content_md,tags,incident_id,
            created_by,updated_by,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?,?) RETURNING id",
        params![
            org,
            project,
            content.title,
            content.content_md,
            content.stored_tags()?,
            content.incident_id,
            user,
            user,
            time_column(at),
            time_column(at)
        ],
        |row| row.get(0),
    )?)
}

/// Takes the row's lock, so that of two updates at once the second sees the first.
pub fn lock(db: &Connection, project: &str, id: i64) -> Result<()> {
    db.execute(
        "UPDATE post_mortems SET id=id WHERE id=? AND project_id=?",
        params![id, project],
    )?;
    Ok(())
}

pub fn update(
    db: &Connection,
    project: &str,
    id: i64,
    content: &Content,
    user: i64,
    at: &str,
) -> Result<()> {
    db.execute(
        "UPDATE post_mortems SET title=?,content_md=?,tags=?,incident_id=?,updated_by=?,updated_at=?
        WHERE id=? AND project_id=?",
        params![
            content.title,
            content.content_md,
            content.stored_tags()?,
            content.incident_id,
            user,
            time_column(at),
            id,
            project
        ],
    )?;
    Ok(())
}

/// Returns whether there was one.
pub fn delete(db: &Connection, project: &str, id: i64) -> Result<bool> {
    let deleted = db.execute(
        "DELETE FROM post_mortems WHERE project_id=? AND id=?",
        params![project, id],
    )?;
    Ok(deleted > 0)
}
