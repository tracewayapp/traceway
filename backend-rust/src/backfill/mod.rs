//! Changes to stored data that SQL migrations cannot make. Each runs once per database, on the start
//! after an upgrade.

mod browser;
mod host_agent;
mod source_maps;
mod widget_groups;

use std::sync::Arc;

use anyhow::Context;
use rusqlite::params;

use crate::{
    Connection, app::App, db::dialect::time_column, db::reset::connection, json::canonical,
    models::dashboard::Definition, monitoring, time::now,
};

/// A change, by the name under which `backfill_runs` remembers it.
struct Change {
    name: &'static str,
    /// Holds back the other servers of the instance.
    lock: i64,
    /// Tells how many dashboards it changed.
    run: fn(&Connection) -> anyhow::Result<usize>,
    /// For the log, after the number.
    done: &'static str,
}

const CHANGES: &[Change] = &[
    Change {
        name: "dashboards",
        lock: 824_737_001,
        run: widget_groups::convert,
        done: "widget group(s) became dashboards",
    },
    Change {
        name: "otel-agent-dashboard-sources-v2",
        lock: 824_737_006,
        run: host_agent::update_sources,
        done: "host agent dashboard(s) got the sources of the current template",
    },
    Change {
        name: "otel-agent-filesystem-utilization-v1",
        lock: 824_737_006,
        run: host_agent::fix_filesystem,
        done: "host agent dashboard(s) got a working filesystem widget",
    },
    Change {
        name: "browser-project-default-dashboards-v2.1",
        lock: 824_737_008,
        run: browser::add_dashboards,
        done: "browser project(s) got the Web Performance dashboard",
    },
    Change {
        name: "browser-performance-dashboard-percentiles",
        lock: 824_737_007,
        run: browser::show_percentiles,
        done: "Web Performance dashboard(s) show percentiles now",
    },
];

/// The source maps follow in the background: they are read from storage, and are found where they are
/// until then.
pub fn run(app: &Arc<App>) -> anyhow::Result<()> {
    let mut db = connection(&app.main);
    for change in CHANGES {
        let name = change.name;
        let changed = once(&mut db, change).with_context(|| format!("data migration {name}"))?;
        if changed > 0 {
            monitoring::log(&format!("Data migration: {changed} {}", change.done));
        }
    }
    drop(db);
    source_maps::start(app);
    Ok(())
}

fn once(db: &mut Connection, change: &Change) -> anyhow::Result<usize> {
    let transaction = db.transaction()?;
    lock(&transaction, &change.lock.to_string())?;
    let is_done = transaction
        .prepare("SELECT 1 FROM backfill_runs WHERE name=?")?
        .exists([change.name])?;
    if is_done {
        return Ok(0);
    }
    let changed = (change.run)(&transaction)?;
    transaction.execute(
        "INSERT INTO backfill_runs(name,ran_at) VALUES(?,?)",
        params![change.name, time_column(&now())],
    )?;
    transaction.commit()?;
    Ok(changed)
}

/// Waits for the servers that hold the same key, and holds it until the transaction ends.
#[cfg(feature = "pgch")]
fn lock(transaction: &Connection, key: &str) -> rusqlite::Result<()> {
    let sql = format!("SELECT pg_advisory_xact_lock({key})");
    transaction.query_row(&sql, [], |_| Ok(()))
}

/// No other server has this database.
#[cfg(not(feature = "pgch"))]
fn lock(_: &Connection, _: &str) -> rusqlite::Result<()> {
    Ok(())
}

/// The widgets a template has now, or nothing when this database does not have it.
fn template(db: &Connection, key: &str) -> anyhow::Result<Option<Definition>> {
    let found = definitions(
        db,
        "SELECT id,CAST(definition AS TEXT) FROM dashboard_templates WHERE key=?",
        key,
    )?;
    Ok(found.into_iter().next().map(|(_, definition)| definition))
}

/// Edits every dashboard that was made from a template. `edit` tells whether it changed anything.
fn edit_installed(
    db: &Connection,
    template: &str,
    edit: impl Fn(&mut Definition) -> bool,
) -> anyhow::Result<usize> {
    let installed = definitions(
        db,
        "SELECT id,CAST(definition AS TEXT) FROM dashboards WHERE template_key=?",
        template,
    )?;
    let mut edited = 0;
    for (id, mut definition) in installed {
        if edit(&mut definition) {
            db.execute(
                "UPDATE dashboards SET definition=?,updated_at=? WHERE id=?",
                params![canonical(&definition)?, time_column(&now()), id],
            )?;
            edited += 1;
        }
    }
    Ok(edited)
}

fn definitions(db: &Connection, sql: &str, key: &str) -> anyhow::Result<Vec<(i64, Definition)>> {
    let stored = db
        .prepare(sql)?
        .query_map([key], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect::<rusqlite::Result<Vec<(i64, String)>>>()?;
    stored
        .into_iter()
        .map(|(id, text)| {
            let definition =
                Definition::stored(&text).with_context(|| format!("the widgets of {key} {id}"))?;
            Ok((id, definition))
        })
        .collect()
}
