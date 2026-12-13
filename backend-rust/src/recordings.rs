use super::*;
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
    last_drop: Mutex<Option<Instant>>,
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
                last_drop: Mutex::new(None),
            },
            rx,
        )
    }
    pub fn enqueue(&self, job: Job) {
        if self.jobs.try_send(job).is_err()
            && let Ok(mut last) = self.last_drop.lock()
            && last.is_none_or(|t| t.elapsed() >= Duration::from_secs(60))
        {
            *last = Some(Instant::now());
            internal("recording upload queue disabled or full, dropping segments");
        }
    }
}

pub fn start(app: &Arc<App>, rx: Receiver<Job>) {
    let workers = size("SESSION_RECORDING_UPLOAD_WORKERS", 0, 32);
    if workers == 0 {
        return;
    }
    let jobs = Arc::new(tokio::sync::Mutex::new(rx));
    let (done, uploads) = channel(BATCH);
    for _ in 0..workers {
        let jobs = jobs.clone();
        let done = done.clone();
        tokio::spawn(async move {
            loop {
                let next = jobs.lock().await.recv().await;
                let Some(mut job) = next else { break };
                match tokio::task::spawn_blocking(move || {
                    storage::write(&job.key, &std::mem::take(&mut job.body))?;
                    Ok::<_, anyhow::Error>(job)
                })
                .await
                {
                    Ok(Ok(row)) => {
                        if done.send(row).await.is_err() {
                            break;
                        }
                    }
                    Ok(Err(e)) => {
                        internal(e);
                    }
                    Err(e) => {
                        internal(e);
                    }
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
        if let Err(e) = tokio::task::spawn_blocking(move || insert(&app, pending)).await {
            internal(e);
        }
    }
}
fn insert(app: &App, rows: Vec<Job>) -> Result<()> {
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
