//! Metrics of browsers and apps. They describe a population, so what the clients of a project send
//! is added up by metric, dimensions and minute before it is stored.

mod catalog;
mod country;
mod dims;
mod flush;
mod seen;
mod share;
mod vitals;

use std::{
    collections::{BTreeMap, HashMap},
    env,
    net::IpAddr,
    sync::{Arc, LazyLock},
    thread,
    time::Duration,
};

use chrono::{DateTime, Utc};
use opentelemetry_proto::tonic::{
    collector::metrics::v1::ExportMetricsServiceRequest,
    metrics::v1::{
        Exemplar, exemplar::Value as Observed, metric::Data, number_data_point::Value as Number,
    },
};
use serde_json::{Value, json};
use uuid::Uuid;

pub(crate) use catalog::{catalog, distribution, good};
pub use country::country;
pub use flush::flush;
pub use vitals::{Vital, observe, vitals};

use crate::{app::App, ingest, models::histogram::Histogram, monitoring, slo, unwind};
use dims::Guard;
use seen::Seen;

/// Points one request can send.
const MAX_POINTS: usize = 2000;
/// Observations an address can send for a project in a minute.
const MAX_OBSERVATIONS: f64 = 6000.;
/// Sessions a series keeps as examples in an hour.
const EXAMPLES: u8 = 3;
/// How late a measurement can come.
const MAX_AGE: i64 = 72 * HOUR;
/// How far ahead the clock of a client can be.
const MAX_AHEAD: i64 = 5 * MINUTE;

const MINUTE: i64 = 60_000;
const HOUR: i64 = 60 * MINUTE;
const DAY: i64 = 24 * HOUR;

static MAX_CELLS: LazyLock<usize> = LazyLock::new(|| setting("CLIENT_METRICS_MAX_CELLS", 500_000));

fn setting(name: &str, default: usize) -> usize {
    let value = env::var(name).ok().and_then(|value| value.parse().ok());
    value.filter(|value| *value > 0).unwrap_or(default)
}

/// Dimensions or attributes by name.
type Fields = BTreeMap<String, String>;

#[derive(Clone, Hash, Eq, PartialEq)]
struct Key {
    project: String,
    name: String,
    minute: i64,
    dims: Fields,
}

/// What was measured of a series in a minute.
#[derive(Default)]
struct Cell {
    count: f64,
    histogram: Histogram,
}

/// A session to open from a bad percentile. A series keeps a few an hour, never a list of everyone
/// who had a bad time.
struct Example {
    project: String,
    name: String,
    dims: Fields,
    nanos: i64,
    value: f64,
    session: String,
    target: String,
}

/// Where measurements come from.
struct Source<'a> {
    project: &'a str,
    ip: IpAddr,
    country: &'a str,
    /// When they arrived, in milliseconds.
    now: i64,
    resource: &'a Fields,
}

impl Source<'_> {
    fn get(&self, key: &str) -> &str {
        self.resource.get(key).map_or("", String::as_str)
    }

    fn number(&self, key: &str) -> Option<f64> {
        self.get(key).parse().ok().filter(|n| *n > 0.)
    }

    /// When a measurement was taken, in nanoseconds: the clock of a client that says when it sent
    /// the upload is corrected.
    fn time(&self, nanos: u64, measurement: &Measurement) -> i64 {
        if nanos == 0 {
            return self.now * 1_000_000;
        }
        let sent = match measurement {
            Measurement::Event(_) => None,
            _ => self.number("traceway.sent_at"),
        };
        let late = sent.map_or(0, |sent| self.now - sent as i64);
        let nanos = i64::try_from(nanos).unwrap_or(i64::MAX);
        nanos.saturating_add(late.saturating_mul(1_000_000))
    }

    /// How many clients one that was sampled stands for.
    fn weight(&self, measurement: &Measurement) -> f64 {
        let sampled = match measurement {
            Measurement::Event(_) => None,
            _ => self
                .number("traceway.sample_rate")
                .filter(|rate| *rate < 1.),
        };
        sampled.map_or(1., |rate| (1. / rate).min(1000.))
    }
}

enum Measurement {
    Count(f64),
    Distribution(Histogram, Vec<Exemplar>),
    /// One value, from an event instead of a client's own metrics.
    Event(f64),
}

/// Whether a metric counts people, each of whom is one however much they do.
fn counts_users(name: &str) -> bool {
    name.starts_with("browser.user") || name.starts_with("app.user")
}

impl Measurement {
    /// How many observations it uses up of what an address can send.
    fn cost(&self, name: &str, is_listed: bool) -> f64 {
        let cost = match self {
            Self::Distribution(h, _) => h.count,
            Self::Event(_) => 1.,
            // What a project counts for itself may be bytes.
            Self::Count(n) if !is_listed => f64::from(u8::from(*n > 0.)),
            // Frames come 60 a second.
            Self::Count(n) if name.starts_with("app.frames.") => n / 60.,
            Self::Count(n) => *n,
        };
        if counts_users(name) {
            cost.min(1.)
        } else {
            cost
        }
    }
}

fn bucket(value: f64) -> i32 {
    (value.log2() * 8.).ceil() as i32 - 1
}

/// The distribution of one value.
fn single(value: f64) -> Histogram {
    let mut h = Histogram {
        min: value,
        max: value,
        count: 1.,
        squares: 1.,
        total: value,
        ..Default::default()
    };
    if value < 1e-6 {
        h.zero = 1.;
    } else {
        h.buckets.insert(bucket(value), 1.);
    }
    h
}

/// Moves what is over a limit to the limit.
fn clamp(h: &mut Histogram, limit: f64) {
    h.total = h.total.min(h.count * limit);
    h.min = h.min.min(limit);
    h.max = h.max.min(limit);
    let top = bucket(limit);
    let over: f64 = h.buckets.split_off(&(top + 1)).into_values().sum();
    if over > 0. {
        *h.buckets.entry(top).or_default() += over;
    }
}

/// Why a measurement was not taken.
const REASONS: [&str; 10] = [
    "unknown_metric",
    "cardinality",
    "late",
    "rate_limit",
    "request_limit",
    "memory",
    "unsupported",
    "temporality",
    "flush_failed",
    "duplicate",
];

#[derive(Default)]
pub struct Pipeline {
    cells: HashMap<Key, Cell>,
    examples: Vec<Example>,
    /// How many examples each series has in an hour, named by its first minute.
    kept: HashMap<Key, u8>,
    guards: HashMap<String, Guard>,
    batches: Seen,
    /// The observations of each address in `minute`.
    limits: HashMap<(String, IpAddr), f64>,
    minute: i64,
    requests: u64,
    pub(crate) observed: u64,
    duplicates: u64,
    folded: u64,
    flushes: u64,
    flush_ms: u128,
    flush_rows: usize,
    dropped: HashMap<&'static str, usize>,
    /// What the guards admitted and the other replicas do not know yet.
    unsaved: Vec<(String, dims::Entry)>,
    synced: Option<DateTime<Utc>>,
    counted: Option<DateTime<Utc>>,
}

impl Pipeline {
    pub fn health(&self) -> Value {
        let count = |reason| self.dropped.get(reason).copied().unwrap_or_default();
        let dropped = REASONS.map(|reason| (reason, count(reason)));
        json!({
            "requests": self.requests,
            "observations": self.observed,
            "cells": self.cells.len(),
            "maxCells": *MAX_CELLS,
            "foldedDimensions": self.folded,
            "flushes": self.flushes,
            "lastFlushMs": self.flush_ms,
            "lastFlushRows": self.flush_rows,
            "duplicatePayloads": self.duplicates,
            "dropped": BTreeMap::from(dropped),
            "droppedTotal": self.dropped.values().sum::<usize>(),
        })
    }

    fn drop_n(&mut self, reason: &'static str, n: usize) {
        *self.dropped.entry(reason).or_default() += n;
    }

    fn add(
        &mut self,
        source: &Source<'_>,
        name: &str,
        nanos: u64,
        attributes: Fields,
        measurement: Measurement,
    ) {
        if let Err(reason) = self.admit(source, name, nanos, attributes, measurement) {
            self.drop_n(reason, 1);
        }
    }

    /// Adds a measurement to its cell, or says why not.
    fn admit(
        &mut self,
        source: &Source<'_>,
        name: &str,
        nanos: u64,
        attributes: Fields,
        measurement: Measurement,
    ) -> Result<(), &'static str> {
        let now = source.now;
        let nanos = source.time(nanos, &measurement);
        let at = nanos / 1_000_000;
        if !(now - MAX_AGE..=now + MAX_AHEAD).contains(&at) {
            return Err("late");
        }
        let listed = catalog(name);
        let is_count = matches!(measurement, Measurement::Count(_));
        let limit = match listed {
            Some((_, limit)) if is_count == (limit > 0.) => return Err("unsupported"),
            Some((_, limit)) => limit,
            None if matches!(measurement, Measurement::Event(_)) => return Err("unknown_metric"),
            None => 1e12,
        };
        let is_listed = listed.is_some();
        let cost = measurement.cost(name, is_listed);
        if cost <= 0. || !cost.is_finite() {
            return Ok(());
        }
        self.charge(source, cost)?;

        let guard = self.guards.entry(source.project.into()).or_default();
        let dims = guard
            .resolve(
                name,
                source.resource,
                &attributes,
                source.country,
                now / DAY,
            )
            .ok_or(if is_listed {
                "cardinality"
            } else {
                "unknown_metric"
            })?;
        self.folded += dims.values().filter(|value| *value == "other").count() as u64;
        let key = Key {
            project: source.project.into(),
            name: name.into(),
            minute: at / MINUTE,
            dims,
        };
        if self.cells.len() >= *MAX_CELLS && !self.cells.contains_key(&key) {
            return Err("memory");
        }
        self.observed += 1;
        let weight = source.weight(&measurement);
        match measurement {
            Measurement::Count(n) => {
                let most = if counts_users(name) { 1. } else { 2e6 };
                self.cells.entry(key).or_default().count += n.min(most) * weight;
            }
            Measurement::Event(value) => {
                let cell = self.cells.entry(key).or_default();
                cell.histogram.merge(single(value.min(limit)));
            }
            Measurement::Distribution(mut h, exemplars) => {
                h.scale(weight);
                clamp(&mut h, limit);
                self.keep_examples(&key, nanos, limit, exemplars);
                self.cells.entry(key).or_default().histogram.merge(h);
            }
        }
        Ok(())
    }

    /// Takes observations off what an address can send in this minute.
    fn charge(&mut self, source: &Source<'_>, cost: f64) -> Result<(), &'static str> {
        const MAX_ADDRESSES: usize = 65_536;
        let minute = source.now / MINUTE;
        if self.minute != minute {
            self.minute = minute;
            self.limits.clear();
        }
        let address = (source.project.into(), source.ip.to_canonical());
        if !self.limits.contains_key(&address) && self.limits.len() >= MAX_ADDRESSES {
            return Err("rate_limit");
        }
        let used = self.limits.entry(address).or_default();
        // A balancer spreads one address over every replica.
        if *used + cost > MAX_OBSERVATIONS / slo::instances() as f64 {
            return Err("rate_limit");
        }
        *used += cost;
        Ok(())
    }

    fn keep_examples(&mut self, series: &Key, nanos: i64, limit: f64, exemplars: Vec<Exemplar>) {
        for exemplar in exemplars {
            let fields = ingest::attrs(&exemplar.filtered_attributes);
            let session = fields.get("session.id");
            let Some(session) = session.filter(|id| Uuid::parse_str(id).is_ok()) else {
                continue;
            };
            let value = match exemplar.value {
                Some(Observed::AsDouble(value)) => value,
                Some(Observed::AsInt(value)) => value as f64,
                None => continue,
            };
            let hour = Key {
                minute: series.minute.div_euclid(60) * 60,
                ..series.clone()
            };
            let kept = self.kept.entry(hour).or_default();
            if *kept == EXAMPLES {
                return;
            }
            *kept += 1;
            let target = fields.get("traceway.target").map_or("", String::as_str);
            self.examples.push(Example {
                project: series.project.clone(),
                name: series.name.clone(),
                dims: series.dims.clone(),
                nanos,
                value: value.min(limit),
                session: session.clone(),
                target: target[..target.floor_char_boundary(100)].into(),
            });
        }
    }

    pub fn ingest(
        &mut self,
        project: &str,
        ip: IpAddr,
        country: &str,
        batch: ExportMetricsServiceRequest,
    ) {
        self.requests += 1;
        let mut points = 0;
        for resource in batch.resource_metrics {
            let fields = ingest::attrs(&resource.resource.unwrap_or_default().attributes);
            let source = Source {
                project,
                resource: &fields,
                now: Utc::now().timestamp_millis(),
                ip,
                country,
            };
            if self.is_resent(&source) {
                self.duplicates += 1;
                self.drop_n("duplicate", 1);
                continue;
            }
            let scopes = resource.scope_metrics.into_iter();
            for metric in scopes.flat_map(|scope| scope.metrics) {
                let mut add = |nanos, attributes: &[_], measurement| {
                    points += 1;
                    if points > MAX_POINTS {
                        self.drop_n("request_limit", 1);
                    } else {
                        let attributes = ingest::attrs(attributes);
                        self.add(&source, &metric.name, nanos, attributes, measurement);
                    }
                };
                // Only what was measured since the upload before can be added up.
                match metric.data {
                    Some(Data::Histogram(h)) if h.aggregation_temporality == 1 => {
                        for p in h.data_points {
                            let measured = Histogram::explicit(&p);
                            let measured = Measurement::Distribution(measured, p.exemplars);
                            add(p.time_unix_nano, &p.attributes, measured);
                        }
                    }
                    Some(Data::ExponentialHistogram(h)) if h.aggregation_temporality == 1 => {
                        for p in h.data_points {
                            let measured = Histogram::exponential(&p);
                            let measured = Measurement::Distribution(measured, p.exemplars);
                            add(p.time_unix_nano, &p.attributes, measured);
                        }
                    }
                    Some(Data::Sum(s)) if s.is_monotonic && s.aggregation_temporality == 1 => {
                        for p in s.data_points {
                            let n = match p.value {
                                Some(Number::AsInt(n)) => n as f64,
                                Some(Number::AsDouble(n)) => n,
                                None => continue,
                            };
                            add(p.time_unix_nano, &p.attributes, Measurement::Count(n));
                        }
                    }
                    Some(Data::Gauge(g)) => self.drop_n("unsupported", g.data_points.len()),
                    Some(Data::ExponentialHistogram(h)) => {
                        self.drop_n("temporality", h.data_points.len());
                    }
                    Some(Data::Histogram(h)) => self.drop_n("temporality", h.data_points.len()),
                    Some(Data::Sum(s)) => self.drop_n("temporality", s.data_points.len()),
                    _ => {}
                }
            }
        }
    }

    /// Whether this is the second try of an upload that did arrive.
    fn is_resent(&mut self, source: &Source<'_>) -> bool {
        let id = source.get("traceway.batch_id");
        (1..=64).contains(&id.len())
            && self.batches.insert(source.project, id, source.now)
            && source.get("traceway.retry") == "true"
    }
}

pub fn start(app: &Arc<App>) {
    country::load();
    let sync = |app: &App| {
        if let Some(Err(e)) = unwind::tick(|| share::sync(app)) {
            monitoring::capture_error("client metrics caps could not be shared", &e);
        }
    };
    sync(app);
    let weak = Arc::downgrade(app);
    let period = Duration::from_secs(setting("CLIENT_METRICS_FLUSH_SECONDS", 10) as u64);
    thread::spawn(move || {
        loop {
            thread::sleep(period);
            let Some(app) = weak.upgrade() else { break };
            if let Some(Err(e)) = unwind::tick(|| flush(&app)) {
                monitoring::capture_error("client metrics flush failed", &e);
            }
            sync(&app);
        }
    });
}
