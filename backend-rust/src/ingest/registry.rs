//! The metric registry, which the dashboard reads types and units from, filled in from uploads.

use std::{
    borrow::Cow,
    collections::{BTreeMap, HashMap},
    sync::{Arc, Condvar, Mutex, PoisonError},
    thread,
    time::Duration,
};

use crate::{
    app::App,
    error::Result,
    monitoring,
    repositories::transactional::metric_registry,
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

/// The metrics of an upload with their types and units. The first definition of a name stays.
#[derive(Default)]
pub struct Names<'a>(BTreeMap<Cow<'a, str>, (&'static str, &'a str)>);

impl<'a> Names<'a> {
    pub fn see(&mut self, name: impl Into<Cow<'a, str>>, kind: &'static str, unit: &'a str) {
        self.0.entry(name.into()).or_insert((kind, unit));
    }

    /// Whether [`Self::register`] would have nothing to do.
    pub fn are_registered(&self, app: &App, project: &str) -> bool {
        let known = app.registered.known.guard();
        let mut names = self.0.iter();
        names.all(|(name, (kind, _))| known.has(project, name, kind))
    }

    /// Called once the points are stored, and never a reason to refuse them: the sender would send
    /// them again. A worker writes the names, so that an upload does not hold its slot for a main
    /// database that is stuck. The next upload tries again what fails.
    pub fn register(self, app: &App, project: &str) {
        let registry = &app.registered;
        let missing: Vec<_> = {
            let known = registry.known.guard();
            let names = self.0.into_iter();
            names
                .filter(|(name, (kind, _))| !known.has(project, name, kind))
                .map(|(name, (kind, unit))| {
                    let key = (project.to_owned(), name.into_owned());
                    (key, (kind, unit.to_owned()))
                })
                .collect()
        };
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
    known: Mutex<Registered>,
    queue: Mutex<Queue>,
    changed: Condvar,
}

/// The types that names have, by project.
#[derive(Default)]
struct Registered {
    projects: HashMap<String, HashMap<String, Vec<&'static str>>>,
    count: usize,
}

impl Registered {
    fn has(&self, project: &str, name: &str, kind: &str) -> bool {
        let kinds = self.projects.get(project).and_then(|names| names.get(name));
        kinds.is_some_and(|kinds| kinds.contains(&kind))
    }

    fn add(&mut self, (project, name, kind): Known) {
        let names = self.projects.entry(project).or_default();
        let kinds = names.entry(name).or_default();
        if !kinds.contains(&kind) {
            kinds.push(kind);
            self.count += 1;
        }
    }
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
            metric_registry::add(&transaction, project, name, kind, unit)?;
        }
        transaction.commit()?;
        drop(db);
        let names = names.iter();
        self.remember(
            names.map(|((project, name), (kind, _))| (project.clone(), name.clone(), *kind)),
        );
        Ok(())
    }

    pub fn knows(&self, (project, name, kind): &Known) -> bool {
        self.known.guard().has(project, name, kind)
    }

    pub fn remember(&self, metrics: impl Iterator<Item = Known>) {
        let mut known = self.known.guard();
        if known.count > REMEMBERED {
            *known = Registered::default();
        }
        metrics.for_each(|metric| known.add(metric));
    }
}
