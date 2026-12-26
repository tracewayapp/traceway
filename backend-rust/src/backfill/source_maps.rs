//! Source maps were once stored by release. Now a project has one of each name, which is the newest.

use std::{collections::HashSet, sync::Arc, thread};

use rusqlite::params;

use crate::{app::App, db::dialect::time_column, monitoring, storage, symbols, time::now};

pub fn start(app: &Arc<App>) {
    let app = app.clone();
    thread::spawn(move || {
        if let Err(e) = run(&app) {
            report(&e);
        }
    });
}

fn report(error: &anyhow::Error) {
    monitoring::capture(format!("moving source maps out of releases: {error:#}"));
}

fn run(app: &App) -> anyhow::Result<()> {
    let projects = app
        .db()?
        .prepare(
            "SELECT DISTINCT project_id FROM source_maps
            WHERE project_id NOT IN (SELECT project_id FROM source_map_flatten_migrations)",
        )?
        .query_map([], |row| row.get(0))?
        .collect::<rusqlite::Result<Vec<String>>>()?;
    let mut moved = 0;
    for project in projects {
        match move_project(app, &project) {
            Ok(()) => moved += 1,
            Err(e) => report(&e.context(format!("project {project}"))),
        }
    }
    if moved > 0 {
        monitoring::log(&format!(
            "Data migration: moved the source maps of {moved} project(s) out of releases"
        ));
    }
    Ok(())
}

fn move_project(app: &App, project: &str) -> anyhow::Result<()> {
    let files = app
        .db()?
        .prepare(
            "SELECT s.file_name,s.storage_key FROM source_maps s
            JOIN (SELECT file_name,MAX(uploaded_at) AS uploaded_at FROM source_maps
                WHERE project_id=? GROUP BY file_name) newest
            ON s.file_name=newest.file_name AND s.uploaded_at=newest.uploaded_at
            WHERE s.project_id=?",
        )?
        .query_map([project, project], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect::<rusqlite::Result<Vec<(String, String)>>>()?;
    let mut moved = HashSet::new();
    for (path, key) in &files {
        let name = path.rsplit('/').next().unwrap_or_default();
        let target = format!("sourcemaps/{project}/{name}");
        if name.is_empty() || !moved.insert(name) || *key == target {
            continue;
        }
        // What was uploaded since the upgrade is newer than anything a release has.
        if stored(&target)?.is_some() {
            continue;
        }
        if let Some(map) = stored(key)? {
            storage::write(&target, &map)?;
            symbols::invalidate(&target);
        }
    }
    app.db()?.execute(
        "INSERT INTO source_map_flatten_migrations(project_id,migrated_at) VALUES(?,?) ON CONFLICT (project_id) DO NOTHING",
        params![project, time_column(&now())],
    )?;
    Ok(())
}

fn stored(key: &str) -> anyhow::Result<Option<Vec<u8>>> {
    match storage::read(key) {
        Ok(file) => Ok(Some(file)),
        Err(e) if storage::not_found(&e) => Ok(None),
        Err(e) => Err(e),
    }
}
