//! Widget groups, which belonged to a project, become dashboards of its organization.

use std::collections::{HashMap, HashSet};

use anyhow::Context;
use rusqlite::params;
use serde_json::{Value, json};

use crate::{
    Connection, Row,
    controllers::dashboards::{Definition, Widget},
    json::canonical,
};

const MAX_NAME: usize = 100;

/// A database that has dashboards already was converted before runs were remembered.
pub fn convert(db: &Connection) -> anyhow::Result<usize> {
    if db.prepare("SELECT 1 FROM dashboards")?.exists([])? {
        return Ok(0);
    }
    let groups = db
        .prepare(
            "SELECT g.id,g.project_id,g.name,COALESCE(g.description,'') AS description,g.created_by,
                CAST(g.created_at AS TEXT) AS created_at,CAST(g.updated_at AS TEXT) AS updated_at,
                p.organization_id,p.name AS project_name
            FROM widget_groups g JOIN projects p ON p.id=g.project_id
            WHERE p.organization_id IS NOT NULL
            ORDER BY g.project_id,g.is_default DESC,g.name",
        )?
        .query_map([], Group::read)?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let mut tabs = HashMap::<&str, i64>::new();
    let mut names = HashMap::<i64, HashSet<String>>::new();
    for group in &groups {
        let position = tabs.entry(&group.project).or_default();
        let taken = names.entry(group.organization).or_default();
        let name = free_name(taken, &group.name, &group.project_name);
        taken.insert(name.to_lowercase());
        group
            .convert(db, &name, *position)
            .with_context(|| format!("widget group {}", group.id))?;
        *position += 1;
    }
    Ok(groups.len())
}

struct Group {
    id: i64,
    project: String,
    project_name: String,
    organization: i64,
    name: String,
    description: String,
    created_by: Option<i64>,
    created_at: String,
    updated_at: String,
}

impl Group {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            project: row.get("project_id")?,
            project_name: row.get("project_name")?,
            organization: row.get("organization_id")?,
            name: row.get("name")?,
            description: row.get("description")?,
            created_by: row.get("created_by")?,
            created_at: row.get("created_at")?,
            updated_at: row.get("updated_at")?,
        })
    }

    fn convert(&self, db: &Connection, name: &str, position: i64) -> anyhow::Result<()> {
        let (rows, widgets): (Vec<i64>, Vec<Widget>) = self.widgets(db)?.into_iter().unzip();
        let mut definition = Definition::new(widgets);
        definition.complete_ids();
        let dashboard: i64 = db.query_row(
            "INSERT INTO dashboards(organization_id,name,description,definition,template_key,
                created_by,created_at,updated_at)
            VALUES(?,?,?,?,NULL,?,?,?) RETURNING id",
            params![
                self.organization,
                name,
                self.description,
                canonical(&definition)?,
                self.created_by,
                self.created_at,
                self.updated_at
            ],
            |row| row.get(0),
        )?;
        db.execute(
            "INSERT INTO project_dashboards(project_id,dashboard_id,position,created_at)
            VALUES(?,?,?,?)",
            params![self.project, dashboard, position, self.created_at],
        )?;
        let ids = definition.widgets.iter().map(|widget| widget.id.as_str());
        self.star(db, dashboard, &rows.into_iter().zip(ids).collect())
    }

    /// The widgets, each with the id it had as a row.
    fn widgets(&self, db: &Connection) -> anyhow::Result<Vec<(i64, Widget)>> {
        let rows = db
            .prepare(
                "SELECT id,title,widget_type,CAST(config AS TEXT) FROM widget_group_widgets
                WHERE widget_group_id=? ORDER BY position",
            )?
            .query_map([self.id], |row| {
                let widget = Widget {
                    title: row.get(1)?,
                    widget_type: row.get(2)?,
                    ..Default::default()
                };
                Ok((row.get(0)?, widget, row.get(3)?))
            })?
            .collect::<rusqlite::Result<Vec<(i64, Widget, Option<String>)>>>()?;
        rows.into_iter()
            .map(|(id, widget, config)| {
                let config = config.filter(|config| !config.is_empty());
                let config = config.map_or(Ok(json!({})), |config| {
                    serde_json::from_str::<Value>(&config)
                });
                let config = config.with_context(|| format!("the config of widget {id}"))?;
                Ok((id, Widget { config, ..widget }))
            })
            .collect()
    }

    /// Keeps on the project's homepage what was there.
    fn star(
        &self,
        db: &Connection,
        dashboard: i64,
        widgets: &HashMap<i64, &str>,
    ) -> anyhow::Result<()> {
        let mut starred = db.prepare(
            "SELECT s.widget_id,s.position,s.col_span,s.size,CAST(s.created_at AS TEXT)
            FROM starred_widgets s JOIN widget_group_widgets w ON w.id=s.widget_id
            WHERE w.widget_group_id=? ORDER BY s.position,s.id",
        )?;
        let starred = starred.query_map([self.id], |row| {
            Ok((
                row.get::<_, i64>(0)?,
                row.get::<_, i64>(1)?,
                row.get::<_, i64>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, String>(4)?,
            ))
        })?;
        for star in starred.collect::<rusqlite::Result<Vec<_>>>()? {
            let (row, position, width, size, created_at) = star;
            let Some(widget) = widgets.get(&row) else {
                continue;
            };
            db.execute(
                "INSERT INTO starred_dashboard_widgets(project_id,dashboard_id,widget_id,position,
                    col_span,size,created_at)
                VALUES(?,?,?,?,?,?,?) ON CONFLICT(project_id,dashboard_id,widget_id) DO NOTHING",
                params![
                    self.project,
                    dashboard,
                    widget,
                    position,
                    width,
                    size,
                    created_at
                ],
            )?;
        }
        Ok(())
    }
}

/// The name of a group as a dashboard. An organization has each name once, so that others get the name
/// of their project with them.
fn free_name(taken: &HashSet<String>, group: &str, project: &str) -> String {
    let is_free = |name: &String| !taken.contains(&name.to_lowercase());
    let plain = cut(group, MAX_NAME);
    if is_free(&plain) {
        return plain;
    }
    let numbered = (2..).map(|number| format!(" {number}"));
    std::iter::once(String::new())
        .chain(numbered)
        .map(|number| {
            let project = cut(project, MAX_NAME - number.len() - " ()".len() - 1);
            let suffix = format!(" ({project}){number}");
            cut(&plain, MAX_NAME - suffix.chars().count()) + &suffix
        })
        .find(is_free)
        .expect("one of the numbers is free")
}

fn cut(text: &str, length: usize) -> String {
    text.chars().take(length).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_name_that_is_taken_gets_the_project_and_then_a_number() {
        let mut taken = HashSet::new();
        let mut pick = |group: &str, project: &str| {
            let name = free_name(&taken, group, project);
            taken.insert(name.to_lowercase());
            name
        };
        assert_eq!(pick("Overview", "API"), "Overview");
        assert_eq!(pick("Overview", "API"), "Overview (API)");
        assert_eq!(pick("overview", "API"), "overview (API) 2");
        let long = "x".repeat(150);
        assert_eq!(pick(&long, "API"), long[..100]);
        let name = pick(&long, &"p".repeat(150));
        assert_eq!(name.len(), 100);
        assert!(name.starts_with("x (p") && name.ends_with("p)"));
    }
}
