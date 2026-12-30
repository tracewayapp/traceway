//! What is finished before the process ends, all under one deadline.

use std::{
    sync::{Arc, mpsc},
    thread,
    time::{Duration, Instant},
};

use tokio::{runtime::Handle, task::JoinHandle};

use crate::{
    app::App, client_metrics, db::dialect::SHARED, error::Result, ext, monitoring, slo, unwind,
};

/// When self-monitoring exports a snapshot at the latest: Docker kills a container after 10 seconds.
const FIRST_FLUSH: Duration = Duration::from_secs(5);

/// Stores the recordings and client metrics that wait, and hands SLO shards and claimed monitor runs
/// back. Self-monitoring keeps exporting throughout, with a snapshot on the way, and shuts down last.
pub fn finish_work(app: &Arc<App>, deadline: Instant, recordings: Option<JoinHandle<()>>) {
    let left = move || deadline.saturating_duration_since(Instant::now());
    let mut work = Work::new(app);
    work.start(finish_recordings(recordings));
    work.start(flush_metrics);
    work.start(|app| report("monitor handoff failed", app.executor.stop(app)));
    if SHARED {
        work.start(|app| report("SLO handoff failed", slo::shards::release(app)));
    }

    let monitored = app.reporter.is_some();
    if monitored && !work.wait((left() / 2).min(FIRST_FLUSH)) {
        work.start(move |_| monitoring::flush(left()));
    }
    let mut finished = work.wait(left());
    if finished {
        // Ingest can still have buffered metrics during the handoffs.
        work.start(flush_metrics);
        finished = work.wait(left());
    }
    if !finished {
        monitoring::log("ERROR: shutdown deadline expired with unfinished work");
    }
    if monitored {
        monitoring::stop(left());
    }
}

/// Threads that work side by side.
struct Work<'a> {
    app: &'a Arc<App>,
    done: mpsc::Sender<()>,
    finished: mpsc::Receiver<()>,
    pending: usize,
}

impl<'a> Work<'a> {
    fn new(app: &'a Arc<App>) -> Self {
        let (done, finished) = mpsc::channel();
        Self {
            app,
            done,
            finished,
            pending: 0,
        }
    }

    fn start(&mut self, work: impl FnOnce(&App) + Send + 'static) {
        self.pending += 1;
        let (app, done) = (self.app.clone(), self.done.clone());
        thread::spawn(move || {
            unwind::tick(|| work(&app));
            let _ = done.send(());
        });
    }

    /// Whether everything finished within `patience`.
    fn wait(&mut self, patience: Duration) -> bool {
        let deadline = Instant::now() + patience;
        while self.pending > 0 {
            let left = deadline.saturating_duration_since(Instant::now());
            if self.finished.recv_timeout(left).is_err() {
                return false;
            }
            self.pending -= 1;
        }
        true
    }
}

fn finish_recordings(uploads: Option<JoinHandle<()>>) -> impl FnOnce(&App) + Send + 'static {
    let runtime = Handle::current();
    move |app| {
        *runtime.block_on(app.draining.write()) = true;
        app.recordings.close();
        // The uploads run on Tokio while extensions flush their usage.
        ext::shut_down();
        if let Some(Err(error)) = uploads.map(|uploads| runtime.block_on(uploads)) {
            monitoring::capture(format!("recording batcher failed during shutdown: {error}"));
        }
    }
}

fn flush_metrics(app: &App) {
    report("client metrics flush failed", client_metrics::flush(app));
}

fn report(failure: &str, result: Result<()>) {
    if let Err(error) = result {
        monitoring::capture_error(failure, &error);
    }
}
