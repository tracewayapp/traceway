//! Uploads session recordings in the background, so that no request waits for the storage. When more
//! arrive than it takes, the newest are dropped.

use std::{
    mem,
    sync::{
        Arc, Mutex, Weak,
        atomic::{AtomicU64, AtomicUsize, Ordering::Relaxed},
    },
    time::{Duration, Instant},
};

use tokio::{
    sync::{
        self,
        mpsc::{Receiver, Sender, channel},
    },
    task::JoinHandle,
    time::timeout_at,
};
use uuid::Uuid;

use crate::{
    app::App,
    environment,
    error::Result,
    monitoring, storage,
    telemetry::{Inserter, params},
    unwind::Lock,
};

const DEFAULT_WORKERS: usize = 32;
const DEFAULT_CAPACITY: usize = 2048;
/// A row is written once this many files are stored, or this much later.
const BATCH: usize = 1000;
const DELAY: Duration = Duration::from_secs(2);
const REPORT_INTERVAL: Duration = Duration::from_secs(60);

/// A segment of a recording: its file, and what the database says about it.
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
    /// None once the server stops.
    jobs: Mutex<Option<Sender<Job>>>,
    counters: Arc<Counters>,
    unreported: Mutex<Unreported>,
}

#[derive(Default)]
struct Counters {
    in_flight: AtomicUsize,
    uploaded: AtomicU64,
    dropped: AtomicU64,
    failed: AtomicU64,
}

pub struct Stats {
    pub waiting: usize,
    pub in_flight: usize,
    pub uploaded: u64,
    pub dropped: u64,
    pub failed: u64,
}

/// The dropped segments that no report has told about.
#[derive(Default)]
struct Unreported {
    segments: u64,
    last_report: Option<Instant>,
}

impl Queue {
    pub fn new() -> (Self, Receiver<Job>) {
        let capacity = setting("SESSION_RECORDING_UPLOAD_QUEUE_SIZE")
            .filter(|capacity| *capacity > 0)
            .unwrap_or(DEFAULT_CAPACITY);
        let (sender, jobs) = channel(capacity);
        let queue = Self {
            jobs: Mutex::new(Some(sender)),
            counters: Arc::default(),
            unreported: Mutex::default(),
        };
        (queue, jobs)
    }

    pub fn enqueue(&self, job: Job) {
        let Some(jobs) = self.jobs.guard().clone() else {
            return;
        };
        if jobs.try_send(job).is_err() {
            self.counters.dropped.fetch_add(1, Relaxed);
            self.report_drop(jobs.max_capacity());
        }
    }

    fn report_drop(&self, capacity: usize) {
        let mut unreported = self.unreported.guard();
        unreported.segments += 1;
        let is_recent = |last: Instant| last.elapsed() < REPORT_INTERVAL;
        if unreported.last_report.is_some_and(is_recent) {
            return;
        }
        unreported.last_report = Some(Instant::now());
        let segments = mem::take(&mut unreported.segments);
        monitoring::capture(format!(
            "session recording uploader dropped {segments} segments due to full queue (cap={capacity})"
        ));
    }

    /// Takes no more. What waits is still uploaded.
    pub fn close(&self) {
        self.jobs.guard().take();
    }

    pub fn stats(&self) -> Stats {
        let waiting = |jobs: &Sender<Job>| jobs.max_capacity() - jobs.capacity();
        Stats {
            waiting: self.jobs.guard().as_ref().map_or(0, waiting),
            in_flight: self.counters.in_flight.load(Relaxed),
            uploaded: self.counters.uploaded.load(Relaxed),
            dropped: self.counters.dropped.load(Relaxed),
            failed: self.counters.failed.load(Relaxed),
        }
    }
}

fn setting(name: &str) -> Option<usize> {
    environment::number(name).filter(|number| *number <= sync::Semaphore::MAX_PERMITS)
}

/// Starts the uploads. The task ends when the queue is closed and everything in it is stored.
pub fn start(app: &Arc<App>, jobs: Receiver<Job>) -> Option<JoinHandle<()>> {
    let workers = setting("SESSION_RECORDING_UPLOAD_WORKERS").unwrap_or(DEFAULT_WORKERS);
    if workers == 0 {
        monitoring::log(
            "Session recording uploader disabled (SESSION_RECORDING_UPLOAD_WORKERS=0); segments will be dropped",
        );
        return None;
    }
    monitoring::log(&format!(
        "Started session recording uploader (workers={workers}, queue={})",
        jobs.max_capacity()
    ));
    let jobs = Arc::new(sync::Mutex::new(jobs));
    let (stored, rows) = channel(BATCH);
    for _ in 0..workers {
        let counters = app.recordings.counters.clone();
        tokio::spawn(upload(jobs.clone(), stored.clone(), counters));
    }
    Some(tokio::spawn(insert_batches(Arc::downgrade(app), rows)))
}

async fn upload(
    jobs: Arc<sync::Mutex<Receiver<Job>>>,
    stored: Sender<Job>,
    counters: Arc<Counters>,
) {
    loop {
        let next = jobs.lock().await.recv().await;
        let Some(mut job) = next else { return };
        let key = job.key.clone();
        counters.in_flight.fetch_add(1, Relaxed);
        let result = monitoring::blocking(move || {
            storage::write(&job.key, &mem::take(&mut job.body)).map(|()| job)
        })
        .await;
        counters.in_flight.fetch_sub(1, Relaxed);
        match result.map_err(Into::into).flatten() {
            Ok(job) => {
                if stored.send(job).await.is_err() {
                    return;
                }
            }
            Err(e) => {
                counters.failed.fetch_add(1, Relaxed);
                monitoring::capture(format!(
                    "failed to write session recording (key={key}): {e}"
                ));
            }
        }
    }
}

/// Runs until the last worker is done.
async fn insert_batches(app: Weak<App>, mut stored: Receiver<Job>) {
    while let Some(first) = stored.recv().await {
        let deadline = tokio::time::Instant::now() + DELAY;
        let mut batch = vec![first];
        while batch.len() < BATCH {
            match timeout_at(deadline, stored.recv()).await {
                Ok(Some(job)) => batch.push(job),
                _ => break,
            }
        }
        let Some(app) = app.upgrade() else { return };
        let inserted = monitoring::blocking(move || insert(&app, &batch));
        if let Err(e) = inserted.await {
            monitoring::capture(format!("failed to insert session recording rows: {e}"));
        }
    }
}

fn insert(app: &App, batch: &[Job]) {
    let counters = &app.recordings.counters;
    let counter = match store(app, batch) {
        Ok(()) => &counters.uploaded,
        Err(e) => {
            let context = format!(
                "failed to insert batch of {} session recording rows",
                batch.len()
            );
            monitoring::capture_error(&context, &e.message());
            &counters.failed
        }
    };
    counter.fetch_add(batch.len() as u64, Relaxed);
}

fn store(app: &App, batch: &[Job]) -> Result<()> {
    let mut db = app.store()?;
    let transaction = db.transaction()?;
    let mut rows = Inserter::new(
        &transaction,
        "session_recordings",
        "id,project_id,exception_id,file_path,recorded_at,session_id,segment_index,ended_at",
    );
    for job in batch {
        rows.add(params![
            Uuid::new_v4().to_string(),
            job.project,
            job.exception.to_string(),
            job.key,
            job.recorded,
            job.session,
            job.index,
            job.end
        ])?;
    }
    rows.finish()?;
    transaction.commit()?;
    Ok(())
}
