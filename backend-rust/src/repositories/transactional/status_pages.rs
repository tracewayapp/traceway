//! Status pages: what an organization shows of its monitors.

use rusqlite::{OptionalExtension, Result, params};
use serde_json::json;

use crate::{
    Connection, Row,
    db::dialect::{EDIT_LOCK, take_turn, time_column},
    models::status_page::{Shown, StatusPage},
    time::display_date,
};

fn read(row: &Row) -> Result<StatusPage> {
    Ok(StatusPage {
        id: row.get("id")?,
        organization_id: row.get("organization_id")?,
        slug: row.get("slug")?,
        name: row.get("name")?,
        is_public: row.get("is_public")?,
        check_ids: row.get("check_ids")?,
        description: row.get("description")?,
        logo_key: row.get("logo_key")?,
        custom_domain: row.get("custom_domain")?,
        created_at: display_date(row.get("created_at")?),
        updated_at: display_date(row.get("updated_at")?),
    })
}

pub fn find(db: &Connection, org: i64, id: i64) -> Result<Option<StatusPage>> {
    select(db, org, id, "")
}

/// Reads a status page to change it.
pub fn lock(tx: &Connection, org: i64, id: i64) -> Result<Option<StatusPage>> {
    select(tx, org, id, EDIT_LOCK)
}

fn select(db: &Connection, org: i64, id: i64, lock: &str) -> Result<Option<StatusPage>> {
    db.query_row(
        &format!("SELECT * FROM status_pages WHERE organization_id=? AND id=?{lock}"),
        [org, id],
        read,
    )
    .optional()
}

pub fn list(db: &Connection, org: i64) -> Result<Vec<StatusPage>> {
    db.prepare("SELECT * FROM status_pages WHERE organization_id=? ORDER BY name,id")?
        .query_map([org], read)?
        .collect()
}

/// The page that everybody sees under this slug.
pub fn public(db: &Connection, slug: &str) -> Result<Option<StatusPage>> {
    db.query_row(
        "SELECT * FROM status_pages WHERE slug=? AND is_public=true",
        [slug.to_lowercase()],
        read,
    )
    .optional()
}

/// The public page that has this domain for its own.
pub fn at_domain(db: &Connection, domain: &str) -> Result<Option<Shown>> {
    db.query_row(
        "SELECT name,slug,description FROM status_pages
                 WHERE custom_domain=? AND is_public=true",
        [domain],
        |row| {
            Ok(Shown {
                name: row.get(0)?,
                slug: row.get(1)?,
                description: row.get(2)?,
            })
        },
    )
    .optional()
}

/// Lets one status page at a time take an address, which no other of the instance may have.
pub fn lock_addresses(tx: &Connection) -> Result<()> {
    take_turn(tx, "SELECT pg_advisory_xact_lock(824739)", &[])
}

/// Whether a page other than `id` has this slug.
pub fn slug_taken(db: &Connection, slug: &str, id: i64) -> Result<bool> {
    db.prepare("SELECT 1 FROM status_pages WHERE slug=? AND id<>?")?
        .exists(params![slug, id])
}

/// Whether a page other than `id` has this domain.
pub fn domain_taken(db: &Connection, domain: &str, id: i64) -> Result<bool> {
    db.prepare("SELECT 1 FROM status_pages WHERE custom_domain=? AND id<>?")?
        .exists(params![domain, id])
}

/// What an admin decides about a status page.
pub struct Settings<'a> {
    pub slug: &'a str,
    pub name: &'a str,
    pub is_public: bool,
    pub check_ids: &'a [i64],
    pub description: &'a str,
    pub custom_domain: &'a str,
}

/// Stores a status page and returns its id.
pub fn insert(db: &Connection, org: i64, settings: &Settings, at: &str) -> Result<i64> {
    db.query_row(
        "INSERT INTO status_pages(organization_id,slug,name,is_public,check_ids,description,custom_domain,
            created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?8) RETURNING id",
        params![
            org,
            settings.slug,
            settings.name,
            settings.is_public,
            json!(settings.check_ids),
            settings.description,
            settings.custom_domain,
            time_column(at)
        ],
        |row| row.get(0),
    )
}

pub fn update(db: &Connection, id: i64, settings: &Settings, at: &str) -> Result<()> {
    db.execute(
        "UPDATE status_pages SET slug=?,name=?,is_public=?,check_ids=?,description=?,custom_domain=?,
        updated_at=? WHERE id=?",
        params![
            settings.slug,
            settings.name,
            settings.is_public,
            json!(settings.check_ids),
            settings.description,
            settings.custom_domain,
            time_column(at),
            id
        ],
    )?;
    Ok(())
}

pub fn set_logo(db: &Connection, id: i64, key: &str, at: &str) -> Result<()> {
    db.execute(
        "UPDATE status_pages SET logo_key=?,updated_at=? WHERE id=?",
        params![key, time_column(at), id],
    )?;
    Ok(())
}

/// Returns whether there was one.
pub fn delete(db: &Connection, org: i64, id: i64) -> Result<bool> {
    let deleted = db.execute(
        "DELETE FROM status_pages WHERE organization_id=? AND id=?",
        [org, id],
    )?;
    Ok(deleted > 0)
}
