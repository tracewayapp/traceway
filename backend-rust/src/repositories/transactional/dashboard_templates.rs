//! Ready-made dashboards, which migrations add.

use rusqlite::OptionalExtension;

use crate::{Connection, Row, error::Result, models::dashboard::Template};

fn read(row: &Row) -> rusqlite::Result<Template> {
    Ok(Template {
        key: row.get("key")?,
        name: row.get("name")?,
        description: row.get("description")?,
        category: row.get("category")?,
        definition: row.get("definition")?,
    })
}

pub fn find(db: &Connection, key: &str) -> Result<Option<Template>> {
    Ok(db
        .query_row(
            "SELECT key,name,description,category,definition FROM dashboard_templates WHERE key=?",
            [key],
            read,
        )
        .optional()?)
}

pub fn list(db: &Connection) -> Result<Vec<Template>> {
    let templates = db
        .prepare(
            "SELECT key,name,description,category,definition FROM dashboard_templates
            ORDER BY category,name",
        )?
        .query_map([], read)?
        .collect::<rusqlite::Result<_>>()?;
    Ok(templates)
}
