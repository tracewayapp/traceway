//! The worker that counts the slices of every objective and publishes its error budget.

use std::{
    env,
    sync::{
        Arc, Mutex,
        atomic::{AtomicI64, AtomicUsize, Ordering},
        mpsc::{Receiver, RecvTimeoutError},
    },
    time::{Duration, Instant},
};

use chrono::{TimeDelta, Utc};
use serde_json::{Value, json};

use super::{count::Window, shards};
use crate::{
    app::App,
    db::dialect::SHARED,
    error::{Error, Result, err, internal},
    models::{
        sli::Sli,
        slo::{self, Numbers, Objective, Progress, Slices, Slo, align, seconds},
    },
    monitoring,
    repositories::{telemetry::slo_buckets, transactional::slos},
    time::now,
    unwind::{Lock, tick},
};

const HOUR: i64 = 3600;
pub const DAY: i64 = 24 * HOUR;
/// How much of the telemetry of an indicator one read covers.
const CHUNK: i64 = 6 * HOUR;
/// What reading older history may take of one tick, for all objectives together.
const BACKFILL: Duration = Duration::from_secs(5);

/// A timed-out objective keeps its old numbers, and resumes where it stopped on the next tick.
fn late(slo: &Slo, timeout: Duration) -> Error {
    err(504, &format!("SLO {} timed out after {timeout:?}", slo.id))
}

/// What one pass over an objective took.
#[derive(Default)]
struct Pass {
    reading: Duration,
    storing: Duration,
    publishing: Duration,
    slices: usize,
    published: bool,
    /// Why older history could not be read. What was read is stored all the same.
    failed: Option<Error>,
}

/// What a pass read of the telemetry.
struct Fresh {
    slices: Slices,
    gap: Option<(i64, i64)>,
    /// How far back the history is complete.
    history: i64,
    failed: Option<Error>,
}

/// Whether the own slot of an objective began since the last pass. The slots are spread by id, so
/// not every objective reads further back on one tick, and a restart skips none.
fn due(id: i64, interval: i64, last: Option<i64>, now: i64) -> bool {
    let offset = (id as u64).wrapping_mul(2_654_435_761) % interval as u64;
    let slot = |at: i64| (at - offset as i64).div_euclid(interval);
    last.is_none_or(|last| slot(now) > slot(last))
}

/// How far behind its last slice an objective is counted again, for telemetry that arrived late.
fn horizon(sli: &Sli, id: i64, last: Option<i64>, now: i64) -> i64 {
    let sessions = matches!(sli, Sli::Session(_));
    if sessions && due(id, DAY, last, now) {
        return 3 * DAY;
    }
    if !due(id, 900, last, now) {
        return 600;
    }
    match sli {
        Sli::Session(_) => 2 * HOUR + 1500,
        Sli::Task(_) => 6 * HOUR + 1500,
        _ => HOUR + 900,
    }
}

/// One objective in one tick. The last slices are counted first, then as much older history as
/// fits before `deadline`: what is left continues on the next tick.
struct Run<'a> {
    app: &'a App,
    objective: &'a Objective,
    step: i64,
    from: i64,
    to: i64,
    timeout: Duration,
    deadline: Instant,
}

impl Run<'_> {
    fn new<'a>(
        app: &'a App,
        objective: &'a Objective,
        timeout: Duration,
        deadline: Instant,
    ) -> Run<'a> {
        let step = 60 * objective.slo.bucket_minutes;
        let to = align(Utc::now().timestamp(), step);
        Run {
            app,
            objective,
            step,
            from: to - objective.slo.window_days * DAY,
            to,
            timeout,
            deadline,
        }
    }

    fn pass(&self) -> Result<Pass> {
        let slo = &self.objective.slo;
        let started = Instant::now();
        if slo.last_bucket_at.is_none() {
            // The slices of an earlier definition.
            slo_buckets::clear(&*self.app.store()?, &slo.project_id, slo.id)?;
        }
        let fresh = self.count(started + self.timeout)?;
        let mut pass = Pass {
            reading: started.elapsed(),
            slices: fresh.slices.len(),
            ..Pass::default()
        };
        self.publish(&fresh, &mut pass)?;
        pass.failed = fresh.failed;
        Ok(pass)
    }

    fn count(&self, until: Instant) -> Result<Fresh> {
        let slo = &self.objective.slo;
        let sli = slo.sli()?;
        let since = seconds(&slo.sli_since).unwrap_or(self.from);
        let read = |from, to| {
            Window {
                project: &slo.project_id,
                sli: &sli,
                step: self.step,
                from,
                to,
                since,
                until: Some(until),
            }
            .count(self.app)
            .map_err(|error| error.or_overdue(until, late(&self.objective.slo, self.timeout)))
        };

        let mut start = align(self.to - DAY, self.step);
        let mut gap = self.objective.gap;
        if let Some(latest) = seconds(&slo.last_bucket_at) {
            let computed = seconds(&slo.computed_at);
            let behind = horizon(&sli, slo.id, computed, Utc::now().timestamp());
            let resume = align(latest - behind, self.step);
            if resume > start {
                start = resume;
            } else if resume < start {
                gap = Some((gap.map_or(resume, |gap| gap.0.min(resume)), start));
            }
        }
        let mut slices = Slices::new();
        for at in (start..self.to).step_by(CHUNK as usize) {
            slices.extend(read(at, self.to.min(at + CHUNK))?);
            if Instant::now() > until {
                return Err(late(&self.objective.slo, self.timeout));
            }
        }

        let chunk = if matches!(sli, Sli::Metric(_)) {
            DAY
        } else {
            CHUNK
        };
        let mut failed = None;
        // Reads backwards from `to`, and says how far it got.
        let mut backfill = |from: i64, mut to: i64| {
            for _ in 0..48 {
                if to <= from || failed.is_some() || Instant::now() >= self.deadline {
                    break;
                }
                let start = from.max(to - chunk);
                match read(start, to) {
                    Ok(older) => {
                        slices.extend(older);
                        to = start;
                    }
                    Err(error) => failed = Some(error),
                }
            }
            to
        };
        let gap = gap
            .map(|(from, to)| (from.max(self.from), to))
            .map(|(from, to)| (from, backfill(from, to)))
            .filter(|(from, to)| to > from);
        let known = seconds(&slo.history_from).map_or(start, |known| known.min(start));
        let history = backfill(self.from, known);
        Ok(Fresh {
            slices,
            gap,
            history,
            failed,
        })
    }

    /// Stores what was read and the numbers that follow from it, unless the objective changed
    /// meanwhile.
    fn publish(&self, fresh: &Fresh, pass: &mut Pass) -> Result<()> {
        let slo = &self.objective.slo;
        let key = (slo.project_id.as_str(), slo.id);
        let _publishing = self.app.slo_publish.guard();
        if SHARED && !shards::owns(self.app, slo.id)? {
            return Ok(());
        }
        if !slos::is_current(&*self.app.db()?, slo)? {
            return Ok(());
        }
        let started = Instant::now();
        let until = started + self.timeout;
        let window = (self.from, self.to);
        let mut slices = self
            .app
            .view(Some(until))
            .and_then(|db| slo_buckets::read(&db, key, window, self.step))
            .map_err(|error| error.or_overdue(until, late(&self.objective.slo, self.timeout)))?;
        pass.publishing = started.elapsed();

        let started = Instant::now();
        if !fresh.slices.is_empty() {
            slo_buckets::write(&mut *self.app.store()?, key, &fresh.slices)?;
        }
        pass.storing = started.elapsed();

        let started = Instant::now();
        slices.extend(&fresh.slices);
        let numbers = Numbers::new(slo.target_percent / 100., &slices, self.from, self.to);
        let progress = Progress {
            history: fresh.history,
            to: self.to,
            gap: fresh.gap,
        };
        slos::publish(&*self.app.db()?, slo, &numbers, &progress, &now())?;
        pass.publishing += started.elapsed();
        pass.published = true;
        Ok(())
    }
}

impl Numbers {
    /// `target` is the share of events that have to be good.
    fn new(target: f64, slices: &Slices, from: i64, to: i64) -> Self {
        let sli = slo::sum(slices, from).ratio();
        let allowed = 1. - target;
        // How many times faster than allowed the last seconds spent the budget.
        let burn_rate = |seconds| {
            sli?;
            let last = slo::sum(slices, to - seconds);
            Some((last.total - last.good) as f64 / last.total.max(1) as f64 / allowed)
        };
        Self {
            status: match sli {
                None => "no_data",
                Some(sli) if sli < target => "breached",
                Some(_) => "ok",
            },
            sli,
            budget_remaining: sli.map(|sli| 100. * (1. - (1. - sli) / allowed)),
            burn_rate_1h: burn_rate(HOUR),
            burn_rate_6h: burn_rate(6 * HOUR),
        }
    }
}

/// What the health endpoint tells about the last tick.
#[derive(Default)]
struct Tick {
    reading: Duration,
    storing: Duration,
    publishing: Duration,
    slices: usize,
    published: u64,
    errors: u64,
    timeouts: u64,
    slowest: Option<(Duration, Value)>,
}

impl Tick {
    fn add(&mut self, slo: &Slo, took: Duration, outcome: &Result<Pass>) {
        if let Ok(pass) = outcome {
            self.reading += pass.reading;
            self.storing += pass.storing;
            self.publishing += pass.publishing;
            self.slices += pass.slices;
            self.published += u64::from(pass.published);
        }
        if let Some(error) = failure(outcome) {
            self.errors += 1;
            self.timeouts += u64::from(error.status() == 504);
        }
        if self.slowest.as_ref().is_none_or(|(most, _)| took > *most) {
            let slowest = json!({
                "id": slo.id,
                "projectId": slo.project_id,
                "kind": slo.sli_kind,
                "durationMs": millis(took),
            });
            self.slowest = Some((took, slowest));
        }
    }
}

fn failure(outcome: &Result<Pass>) -> Option<&Error> {
    match outcome {
        Ok(pass) => pass.failed.as_ref(),
        Err(error) => Some(error),
    }
}

fn millis(duration: Duration) -> f64 {
    duration.as_secs_f64() * 1000.
}

fn refresh(app: &App, settings: &Settings) -> Result<bool> {
    let owned = if SHARED {
        Some(shards::claim(app, settings.interval)?)
    } else {
        None
    };
    let mut objectives = slos::enabled(&*app.read()?)?;
    if let Some(owned) = owned {
        app.health
            .slo_owned
            .store(owned.len() as u64, Ordering::Relaxed);
        objectives.retain(|objective| owned.contains(&shards::of(objective.slo.id)));
    }
    let started = Instant::now();
    app.health
        .slo_started
        .store(Utc::now().timestamp_millis(), Ordering::Relaxed);
    let count = objectives.len();
    // The time for older history is shared, so another objective comes first on each tick.
    static TICKS: AtomicUsize = AtomicUsize::new(0);
    objectives.rotate_left(TICKS.fetch_add(1, Ordering::Relaxed) % count.max(1));

    let deadline = started + BACKFILL;
    let queue = Mutex::new(objectives.into_iter());
    let tick = Mutex::new(Tick::default());
    std::thread::scope(|scope| {
        for _ in 0..settings.workers {
            scope.spawn(|| {
                loop {
                    let Some(objective) = queue.guard().next() else {
                        break;
                    };
                    let began = Instant::now();
                    let outcome = Run::new(app, &objective, settings.timeout, deadline).pass();
                    let took = began.elapsed();
                    tick.guard().add(&objective.slo, took, &outcome);
                    report(app, &objective.slo, failure(&outcome));
                }
            });
        }
    });
    app.health.slo_started.store(0, Ordering::Relaxed);

    let tick = tick.into_inner().map_err(internal)?;
    *app.health.slo_tick.guard() = Some(json!({
        "at": now(),
        "durationMs": millis(started.elapsed()),
        "computeMs": millis(tick.reading),
        "storeMs": millis(tick.storing),
        "snapshotMs": millis(tick.publishing),
        "slos": count,
        "errors": tick.errors,
        "timeouts": tick.timeouts,
        "fullSnapshots": tick.published,
        "buckets": tick.slices,
        "slowest": tick.slowest.map(|(_, slowest)| slowest),
    }));
    let pruned = pruned(app);
    Ok(count > 0 || pruned)
}

fn pruned(app: &App) -> bool {
    prune(app).unwrap_or_else(|error| {
        monitoring::capture_error("failed to prune slo buckets", &error);
        false
    })
}

/// Deletes slices no objective can reach any more, once a day. ClickHouse does it by itself.
fn prune(app: &App) -> Result<bool> {
    const RETENTION_DAYS: i64 = 120;
    static LAST: AtomicI64 = AtomicI64::new(0);
    if slo_buckets::EXPIRES {
        return Ok(false);
    }
    let now = Utc::now();
    if now.timestamp() - LAST.load(Ordering::Relaxed) < DAY {
        return Ok(false);
    }
    let oldest = now - TimeDelta::days(RETENTION_DAYS);
    slo_buckets::delete_before(&*app.store()?, oldest)?;
    LAST.store(now.timestamp(), Ordering::Relaxed);
    Ok(true)
}

fn report(app: &App, slo: &Slo, error: Option<&Error>) {
    let Some(error) = error else {
        app.health.slo_computed.fetch_add(1, Ordering::Relaxed);
        return;
    };
    monitoring::capture_error(
        &format!("failed to compute SLO {} ({})", slo.id, slo.sli_kind),
        error,
    );
    app.health.slo_errors.fetch_add(1, Ordering::Relaxed);
    if error.status() == 504 {
        app.health.slo_timeouts.fetch_add(1, Ordering::Relaxed);
    }
}

struct Settings {
    interval: u64,
    timeout: Duration,
    workers: u64,
}

impl Settings {
    fn from_env() -> Self {
        let read = |key: &str, default, most| bounded(env::var(key).ok(), default, most);
        let interval = env::var("SLO_POLL_SECONDS")
            .ok()
            .and_then(|seconds| seconds.parse().ok())
            .filter(|seconds| *seconds >= 5);
        Self {
            interval: interval.unwrap_or(60),
            timeout: Duration::from_secs(read("SLO_COMPUTE_TIMEOUT_SECONDS", 30, 3600)),
            workers: read("SLO_COMPUTE_WORKERS", 4, 64),
        }
    }
}

fn bounded(value: Option<String>, default: u64, most: u64) -> u64 {
    value
        .and_then(|value| value.trim().parse().ok())
        .filter(|number| *number >= 1)
        .map_or(default, |number: u64| number.min(most))
}

/// Computes every interval, and as soon as an objective changed.
pub fn start(app: &Arc<App>, wakeups: Receiver<()>) {
    let settings = Settings::from_env();
    let weak = Arc::downgrade(app);
    std::thread::spawn(move || {
        while let Some(app) = weak.upgrade() {
            tick(|| {
                monitoring::task("slo.compute", |task| {
                    task.outcome(&refresh(&app, &settings));
                });
            });
            drop(app);
            let interval = Duration::from_secs(settings.interval);
            if wakeups.recv_timeout(interval) == Err(RecvTimeoutError::Disconnected) {
                break;
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::slo::Count;

    #[test]
    fn settings_are_bounded() {
        let read = |value: &str| bounded(Some(value.into()), 4, 64);
        assert_eq!(read("8"), 8);
        assert_eq!(read(" 2 "), 2);
        for refused in ["0", "-3", "x"] {
            assert_eq!(read(refused), 4);
        }
        assert_eq!(read("1000"), 64);
        assert_eq!(bounded(None, 4, 64), 4);
    }

    #[test]
    fn a_slot_begins_once_per_interval() {
        assert!(due(7, 900, None, 0));
        let began = (0..900).filter(|at| due(7, 900, Some(*at), at + 1)).count();
        assert_eq!(began, 1);
    }

    #[test]
    fn the_budget_follows_from_the_slices() {
        let count = |good, total| Count { good, total };
        let slices = Slices::from([(0, count(90, 100)), (7 * HOUR, count(100, 100))]);
        let numbers = Numbers::new(0.9, &slices, 0, 8 * HOUR);
        assert_eq!(numbers.status, "ok");
        assert_eq!(numbers.sli, Some(0.95));
        assert!((numbers.budget_remaining.unwrap() - 50.).abs() < 1e-9);
        assert_eq!(numbers.burn_rate_1h, Some(0.));
        let empty = Numbers::new(0.9, &Slices::new(), 0, HOUR);
        assert_eq!((empty.status, empty.burn_rate_1h), ("no_data", None));
    }
}
