use super::*;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering::Relaxed};
use tokio::sync::mpsc::{Receiver, Sender, channel};

pub struct Job {
    pub project: String,
    pub exception: Uuid,
    pub key: String,
    pub body: Vec<u8>,
    pub recorded: String,
    pub session: Option<String>,
    pub index: i32,
    pub end: Option<String>,
}
pub struct Queue {
    jobs: Sender<Job>,
    last_drop: Mutex<(Option<Instant>, u64)>,
    counters: Arc<Counters>,
}
#[derive(Default)]
struct Counters {
    in_flight: AtomicUsize,
    uploaded: AtomicU64,
    dropped: AtomicU64,
    failed: AtomicU64,
}
const BATCH: usize = 1000;
const WAIT: Duration = Duration::from_secs(2);

fn size(name: &str, min: usize, default: usize) -> usize {
    env::var(name)
        .ok()
        .and_then(|v| v.trim().parse::<usize>().ok())
        .filter(|n| (min..=tokio::sync::Semaphore::MAX_PERMITS).contains(n))
        .unwrap_or(default)
}

impl Queue {
    pub fn new() -> (Queue, Receiver<Job>) {
        let (jobs, rx) = channel(size("SESSION_RECORDING_UPLOAD_QUEUE_SIZE", 1, 2048));
        (
            Self {
                jobs,
                last_drop: Mutex::new((None, 0)),
                counters: Arc::default(),
            },
            rx,
        )
    }
    pub fn stats(&self) -> (usize, usize, u64, u64, u64) {
        let c = &self.counters;
        (
            self.jobs.max_capacity() - self.jobs.capacity(),
            c.in_flight.load(Relaxed),
            c.uploaded.load(Relaxed),
            c.dropped.load(Relaxed),
            c.failed.load(Relaxed),
        )
    }
    pub fn enqueue(&self, job: Job) {
        let full = self.jobs.try_send(job).is_err();
        if full {
            self.counters.dropped.fetch_add(1, Relaxed);
        }
        if full {
            let mut last = self.last_drop.guard();
            last.1 += 1;
            if last
                .0
                .is_none_or(|t| t.elapsed() >= Duration::from_secs(60))
            {
                let report = std::mem::take(&mut last.1);
                last.0 = Some(Instant::now());
                monitoring::capture(format!(
                    "session recording uploader dropped {report} segments due to full queue (cap={})",
                    self.jobs.max_capacity()
                ));
            }
        }
    }
}

pub fn start(app: &Arc<App>, rx: Receiver<Job>) {
    let workers = size("SESSION_RECORDING_UPLOAD_WORKERS", 0, 32);
    if workers == 0 {
        monitoring::log(
            "Session recording uploader disabled (SESSION_RECORDING_UPLOAD_WORKERS=0); segments will be dropped",
        );
        return;
    }
    monitoring::log(&format!(
        "Started session recording uploader (workers={workers}, queue={})",
        size("SESSION_RECORDING_UPLOAD_QUEUE_SIZE", 1, 2048)
    ));
    let jobs = Arc::new(tokio::sync::Mutex::new(rx));
    let (done, uploads) = channel(BATCH);
    for _ in 0..workers {
        let jobs = jobs.clone();
        let done = done.clone();
        let counters = app.recordings.counters.clone();
        tokio::spawn(async move {
            loop {
                let next = jobs.lock().await.recv().await;
                let Some(mut job) = next else { break };
                let key = job.key.clone();
                counters.in_flight.fetch_add(1, Relaxed);
                let result = monitoring::blocking(move || {
                    storage::write(&job.key, &std::mem::take(&mut job.body))?;
                    Ok::<_, anyhow::Error>(job)
                })
                .await;
                counters.in_flight.fetch_sub(1, Relaxed);
                if !matches!(result, Ok(Ok(_))) {
                    counters.failed.fetch_add(1, Relaxed);
                }
                match result {
                    Ok(Ok(row)) => {
                        if done.send(row).await.is_err() {
                            break;
                        }
                    }
                    Ok(Err(e)) => monitoring::capture(format!(
                        "failed to write session recording (key={key}): {e}"
                    )),
                    Err(e) => monitoring::capture(format!(
                        "failed to write session recording (key={key}): {e}"
                    )),
                }
            }
        });
    }
    tokio::spawn(batch(Arc::downgrade(app), uploads));
}

async fn batch(app: std::sync::Weak<App>, mut rows: Receiver<Job>) {
    let mut tick = tokio::time::interval(WAIT);
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    tick.tick().await;
    let mut items = Vec::new();
    loop {
        tokio::select! {
            _=tick.tick()=>{},
            row=rows.recv()=>match row{
                Some(row)=>{items.push(row);if items.len()<BATCH{continue}},
                None=>break,
            }
        }
        if items.is_empty() {
            continue;
        }
        let Some(app) = app.upgrade() else { break };
        let pending = std::mem::take(&mut items);
        let n = pending.len();
        let inserted = monitoring::blocking(move || {
            if let Err(e) = insert(&app, pending) {
                monitoring::capture_error(
                    &format!("failed to insert batch of {n} session recording rows"),
                    &e.1,
                );
            }
        });
        if let Err(e) = inserted.await {
            monitoring::capture(format!(
                "failed to insert batch of {n} session recording rows: {e}"
            ));
        }
    }
}
fn insert(app: &App, rows: Vec<Job>) -> Result<()> {
    let n = rows.len() as u64;
    let result = write(app, rows);
    let counter = if result.is_ok() {
        &app.recordings.counters.uploaded
    } else {
        &app.recordings.counters.failed
    };
    counter.fetch_add(n, Relaxed);
    result
}
fn write(app: &App, rows: Vec<Job>) -> Result<()> {
    let mut db = app.store()?;
    let tx = db.transaction()?;
    {
        let mut stmt=tx.prepare_cached("INSERT INTO session_recordings(id,project_id,exception_id,file_path,recorded_at,session_id,segment_index,ended_at) VALUES(?,?,?,?,?,?,?,?)")?;
        for j in rows {
            stmt.execute(telemetry::params![
                Uuid::new_v4().to_string(),
                j.project,
                j.exception.to_string(),
                j.key,
                j.recorded,
                j.session,
                j.index,
                j.end
            ])?;
        }
    }
    tx.commit()?;
    Ok(())
}
