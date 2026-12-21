use super::*;
use std::collections::{BTreeMap, HashSet};
use std::sync::mpsc::{SyncSender, sync_channel};

#[derive(Clone, Copy, Hash, PartialEq, Eq)]
pub enum Stage {
    Delivered,
    Applied,
    Received,
}
type Mark = (String, String, Stage);
pub struct Progress(SyncSender<Mark>);

fn write(app: &App, marks: &HashSet<Mark>) -> Result<()> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let at = now();
    for (p, id, stage) in marks {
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
        let (send, recv) = sync_channel::<Mark>(4096);
        (Self(send), move |app| {
            let weak = Arc::downgrade(app);
            std::thread::spawn(move || {
                let mut recent = HashMap::<Mark, Instant>::new();
                while let Ok(mark) = recv.recv() {
                    let Some(app) = weak.upgrade() else { break };
                    let mut batch = HashSet::new();
                    for key in std::iter::once(mark).chain(recv.try_iter().take(511)) {
                        if recent
                            .get(&key)
                            .is_none_or(|t| t.elapsed() > Duration::from_secs(25 * 3600))
                        {
                            batch.insert(key);
                        }
                    }
                    let written = crate::unwind::tick(|| {
                        monitoring::task("captureprogress.record", |t| {
                            if batch.is_empty() {
                                t.skip();
                                return false;
                            }
                            write(&app, &batch)
                                .map_err(|e| {
                                    monitoring::capture_error(
                                        &format!(
                                            "recording progress of {} capture stages",
                                            batch.len()
                                        ),
                                        &e.1,
                                    )
                                })
                                .is_ok()
                        })
                    });
                    if written != Some(true) {
                        continue;
                    }
                    if recent.len() + batch.len() > 65536 {
                        recent.clear()
                    }
                    recent.extend(batch.into_iter().map(|k| (k, Instant::now())));
                }
            });
        })
    }
    pub fn mark(&self, project: &str, id: &str, stage: Stage) {
        let _ = self.0.try_send((project.into(), id.into(), stage));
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
            && let Ok(ids) = crate::go_json::from_str::<Vec<String>>(raw)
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
