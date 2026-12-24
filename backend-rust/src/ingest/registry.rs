//! The metric registry, which the dashboard reads types and units from, filled in from uploads.

use std::{
    collections::{BTreeMap, HashSet},
    sync::{Arc, Condvar, Mutex, PoisonError},
    thread,
    time::Duration,
};

use rusqlite::params;

use crate::{
    app::App,
    error::Result,
    monitoring,
    time::now,
    unwind::{Lock, tick},
};

const REMEMBERED: usize = 200_000;
/// How long an upload waits for its names to be registered, so that its sender finds them there.
const PATIENCE: Duration = Duration::from_secs(1);

/// The type of a metric and its unit.
type Definition = (&'static str, String);
/// A project and the name of a metric.
type Key = (String, String);
/// A metric with its type.
pub type Known = (String, String, &'static str);

/// The metrics of an upload. The first definition of a name stays.
#[derive(Default)]
pub struct Names(BTreeMap<String, Definition>);

impl Names {
    pub fn see(&mut self, name: &str, kind: &'static str, unit: &str) {
        if !self.0.contains_key(name) {
            self.0.insert(name.into(), (kind, unit.into()));
        }
    }

    /// Called once the points are stored, and never a reason to refuse them: the sender would send
    /// them again. A worker writes the names, so that an upload does not hold its slot for a main
    /// database that is stuck. The next upload tries again what fails.
    pub fn register(self, app: &App, project: &str) {
        let registry = &app.registered;
        let names = self.0.into_iter();
        let missing: Vec<_> = names
            .filter(|(name, (kind, _))| !registry.knows(&(project.into(), name.clone(), *kind)))
            .map(|(name, definition)| ((project.to_owned(), name), definition))
            .collect();
        if missing.is_empty() {
            return;
        }
        let mut queue = registry.queue.guard();
        if queue.names.len() < REMEMBERED {
            queue.names.extend(missing);
        }
        queue.asked += 1;
        let ticket = queue.asked;
        registry.changed.notify_all();
        if queue.behind {
            return;
        }
        let (mut queue, waited) = registry
            .changed
            .wait_timeout_while(queue, PATIENCE, |queue| queue.done < ticket)
            .unwrap_or_else(PoisonError::into_inner);
        queue.behind |= waited.timed_out();
    }
}

/// The metrics known to be registered, and those a worker is about to add.
#[derive(Default)]
pub struct Registry {
    known: Mutex<HashSet<Known>>,
    queue: Mutex<Queue>,
    changed: Condvar,
}

#[derive(Default)]
struct Queue {
    names: BTreeMap<Key, Definition>,
    asked: u64,
    done: u64,
    /// An upload gave up waiting for the worker, so the next ones do not start to.
    behind: bool,
}

impl Registry {
    pub fn start(app: &Arc<App>) {
        let app = app.clone();
        thread::spawn(move || {
            loop {
                app.registered.write_next(&app);
            }
        });
    }

    /// Waits for names and writes them.
    fn write_next(&self, app: &App) {
        let (names, asked) = {
            let queue = self.queue.guard();
            let mut queue = self
                .changed
                .wait_while(queue, |queue| queue.done == queue.asked)
                .unwrap_or_else(PoisonError::into_inner);
            (std::mem::take(&mut queue.names), queue.asked)
        };
        let names: Vec<_> = names.into_iter().collect();
        // A project deleted meanwhile fails its own names only.
        for names in names.chunk_by(|((a, _), _), ((b, _), _)| a == b) {
            if let Some(Err(error)) = tick(|| self.write(app, names)) {
                monitoring::capture_error("failed to register metrics", &error);
            }
        }
        let mut queue = self.queue.guard();
        queue.done = asked;
        queue.behind = false;
        drop(queue);
        self.changed.notify_all();
    }

    fn write(&self, app: &App, names: &[(Key, Definition)]) -> Result<()> {
        let mut db = app.db()?;
        let transaction = db.transaction()?;
        for ((project, name), (kind, unit)) in names {
            transaction.execute(
                "INSERT INTO metric_registry(project_id,name,metric_type,unit,created_at) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING",
                params![project, name, kind, unit, now()],
            )?;
        }
        transaction.commit()?;
        drop(db);
        let names = names.iter();
        self.remember(
            names.map(|((project, name), (kind, _))| (project.clone(), name.clone(), *kind)),
        );
        Ok(())
    }

    pub fn knows(&self, metric: &Known) -> bool {
        self.known.guard().contains(metric)
    }

    pub fn remember(&self, metrics: impl Iterator<Item = Known>) {
        let mut known = self.known.guard();
        if known.len() > REMEMBERED {
            known.clear();
        }
        known.extend(metrics);
    }
}
