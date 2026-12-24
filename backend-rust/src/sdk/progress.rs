//! How far each capture got on the clients it matched, noted without making a poll or an upload wait
//! for the main database.

use std::{
    collections::{BTreeMap, HashMap, HashSet},
    sync::{
        Arc, Mutex,
        mpsc::{SyncSender, sync_channel},
    },
    time::{Duration, Instant},
};

use rusqlite::params;
use uuid::Uuid;

use crate::{
    app::App,
    error::Result,
    monitoring, now,
    unwind::{self, Lock},
};

#[derive(Clone, Copy, Hash, PartialEq, Eq)]
pub enum Stage {
    Delivered,
    Applied,
    Received,
}
type Mark = (String, String, Stage);

/// What waits for the writer. A stage noted while it is full is noted again by a later poll or batch.
const PENDING: usize = 1024;
/// Bounds memory when clients send capture ids that do not exist; past it the set starts over.
const RECORDED: usize = 16384;
/// Outlives the longest capture (24 hours).
const TTL: Duration = Duration::from_secs(25 * 3600);

#[derive(Default)]
struct Noted {
    pending: HashMap<Mark, String>,
    recorded: HashMap<Mark, Instant>,
    pruned: Option<Instant>,
    reported: Option<Instant>,
}
impl Noted {
    fn note(&mut self, mark: Mark) -> bool {
        let known = self.recorded.contains_key(&mark) || self.pending.contains_key(&mark);
        if known || self.pending.len() >= PENDING {
            return false;
        }
        self.pending.insert(mark, now());
        true
    }
    /// Ends a batch, whose marks stayed pending while they were written so that none was queued twice.
    /// The marks of a failed one come back with the next report.
    fn settle(&mut self, batch: HashMap<Mark, String>, written: bool) {
        for (mark, _) in batch {
            self.pending.remove(&mark);
            if written {
                self.recorded.insert(mark, Instant::now());
            }
        }
        let hour = Duration::from_secs(3600);
        if self.pruned.is_none_or(|t| t.elapsed() >= hour) {
            self.recorded.retain(|_, t| t.elapsed() <= TTL);
            self.pruned = Some(Instant::now());
        }
        if self.recorded.len() > RECORDED {
            self.recorded.clear()
        }
    }
    fn report(&mut self) -> bool {
        let due = self
            .reported
            .is_none_or(|t| t.elapsed() >= Duration::from_secs(60));
        if due {
            self.reported = Some(Instant::now())
        }
        due
    }
}
pub struct Progress {
    noted: Arc<Mutex<Noted>>,
    wake: SyncSender<()>,
}

fn write(app: &App, marks: &HashMap<Mark, String>) -> Result<()> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    for ((p, id, stage), at) in marks {
        let col = match stage {
            Stage::Received => "received_at",
            Stage::Delivered => "delivered_at",
            Stage::Applied => "applied_at",
        };
        tx.execute(
            &format!(
                "UPDATE sdk_captures SET {col}=? WHERE project_id=? AND id=? AND {col} IS NULL"
            ),
            params![at, p, id],
        )?;
    }
    tx.commit()?;
    Ok(())
}
impl Progress {
    pub fn new() -> (Self, impl FnOnce(&Arc<App>)) {
        let (wake, woken) = sync_channel(1);
        let noted = Arc::new(Mutex::new(Noted::default()));
        let shared = noted.clone();
        (Self { noted, wake }, move |app| {
            let weak = Arc::downgrade(app);
            std::thread::spawn(move || {
                while woken.recv().is_ok() {
                    let Some(app) = weak.upgrade() else { break };
                    let batch = shared.guard().pending.clone();
                    let written = unwind::tick(|| {
                        monitoring::task("captureprogress.record", |t| {
                            if batch.is_empty() {
                                t.skip();
                                return true;
                            }
                            let written = write(&app, &batch);
                            if let Err(e) = &written
                                && shared.guard().report()
                            {
                                monitoring::capture_error(
                                    &format!(
                                        "recording progress of {} capture stages",
                                        batch.len()
                                    ),
                                    &e.message(),
                                )
                            }
                            written.is_ok()
                        })
                    });
                    shared.guard().settle(batch, written == Some(true));
                }
            });
        })
    }
    /// Notes the stage and returns at once: a poll or an ingest batch never waits for the main DB.
    pub fn mark(&self, project: &str, id: &str, stage: Stage) {
        let noted = self.noted.guard().note((project.into(), id.into(), stage));
        if noted {
            let _ = self.wake.try_send(());
        }
    }
}

#[derive(Default)]
pub struct Captures(HashSet<Uuid>);
impl Captures {
    pub fn observe(&mut self, attrs: &BTreeMap<String, String>) {
        if self.0.len() < 20
            && let Some(raw) = attrs
                .get("traceway.capture.ids")
                .filter(|s| s.len() <= 4096)
            && let Ok(ids) = serde_json::from_str::<Vec<String>>(raw)
        {
            for value in ids {
                if let Ok(id) = Uuid::parse_str(&value) {
                    self.0.insert(id);
                }
                if self.0.len() >= 20 {
                    break;
                }
            }
        }
    }
    pub fn commit(self, app: &App, project: &str) {
        for id in self.0 {
            app.progress.mark(project, &id.to_string(), Stage::Received);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn repeats_leave_room() {
        let mark = |n: usize| ("p".to_string(), n.to_string(), Stage::Delivered);
        let mut noted = Noted::default();
        assert!(noted.note(mark(0)));
        assert!((0..5000).all(|_| !noted.note(mark(0))));
        assert_eq!(
            (1..PENDING).filter(|n| noted.note(mark(*n))).count(),
            PENDING - 1
        );
        assert!(!noted.note(mark(PENDING)));

        let batch = noted.pending.clone();
        assert!(!noted.note(mark(0)));
        noted.settle(batch, true);
        assert!(!noted.note(mark(0)));
        assert!(noted.note(mark(PENDING)));

        let failed = noted.pending.clone();
        noted.settle(failed, false);
        assert!(noted.note(mark(PENDING)));
    }
}
