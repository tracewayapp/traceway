//! Metrics, kept per set of tags until the exporter collects them.

use std::{collections::BTreeMap, sync::Mutex};

use opentelemetry_proto::tonic::metrics::v1::{
    AggregationTemporality, Gauge, Metric, NumberDataPoint, Sum, metric::Data,
    number_data_point::Value,
};

use super::{export::enabled, wire::string};
use crate::unwind::Lock;

type Tags = Vec<(String, String)>;
type Series<T> = BTreeMap<(String, Tags), T>;

#[derive(Default)]
struct Instruments {
    gauges: Series<f64>,
    peaks: Series<f64>,
    counts: Series<i64>,
}
static INSTRUMENTS: Mutex<Instruments> = Mutex::new(Instruments {
    gauges: BTreeMap::new(),
    peaks: BTreeMap::new(),
    counts: BTreeMap::new(),
});

/// The time a collection covers, in nanoseconds since 1970.
#[derive(Clone, Copy)]
pub struct Interval {
    /// When this process started to measure.
    pub process: u64,
    pub start: u64,
    pub end: u64,
}

type Observer = Box<dyn Fn(Interval) -> Vec<Metric> + Send>;
static OBSERVERS: Mutex<Vec<Observer>> = Mutex::new(Vec::new());

fn series(name: &str, tags: &[(&str, &str)]) -> (String, Tags) {
    let mut tags: Tags = tags
        .iter()
        .map(|(key, value)| (key.to_string(), value.to_string()))
        .collect();
    tags.sort();
    (name.into(), tags)
}

/// The last value in an export interval.
pub fn gauge(name: &str, value: f64) {
    gauge_of(name, value, &[])
}

pub fn gauge_of(name: &str, value: f64, tags: &[(&str, &str)]) {
    if enabled() && value.is_finite() {
        let series = series(name, tags);
        INSTRUMENTS.guard().gauges.insert(series, value);
    }
}

/// The largest value in an export interval.
pub fn max(name: &str, value: f64, tags: &[(&str, &str)]) {
    if enabled() {
        let mut instruments = INSTRUMENTS.guard();
        let peak = instruments.peaks.entry(series(name, tags)).or_insert(value);
        *peak = peak.max(value);
    }
}

/// How many there were in an export interval.
pub fn count(name: &str, n: i64, tags: &[(&str, &str)]) {
    if enabled() {
        let mut instruments = INSTRUMENTS.guard();
        *instruments.counts.entry(series(name, tags)).or_default() += n;
    }
}

/// Adds metrics that are read at each collection.
pub fn observe(read: impl Fn(Interval) -> Vec<Metric> + Send + 'static) {
    OBSERVERS.guard().push(Box::new(read));
}

pub fn point(value: Value, start: u64, end: u64) -> NumberDataPoint {
    NumberDataPoint {
        start_time_unix_nano: start,
        time_unix_nano: end,
        value: Some(value),
        ..Default::default()
    }
}

pub fn sum(
    name: &str,
    unit: &str,
    monotonic: bool,
    temporality: AggregationTemporality,
    data_points: Vec<NumberDataPoint>,
) -> Metric {
    Metric {
        name: name.into(),
        unit: unit.into(),
        data: Some(Data::Sum(Sum {
            data_points,
            aggregation_temporality: temporality.into(),
            is_monotonic: monotonic,
        })),
        ..Default::default()
    }
}

/// The points of each metric, by its name.
fn points<T>(
    series: Series<T>,
    value: fn(T) -> Value,
    interval: Interval,
) -> BTreeMap<String, Vec<NumberDataPoint>> {
    let mut metrics = BTreeMap::<String, Vec<_>>::new();
    for ((name, tags), of) in series {
        let mut point = point(value(of), interval.start, interval.end);
        point.attributes = tags
            .iter()
            .map(|(key, value)| string(key, value.as_str()))
            .collect();
        metrics.entry(name).or_default().push(point);
    }
    metrics
}

pub fn collect(interval: Interval) -> Vec<Metric> {
    let Instruments {
        gauges,
        peaks,
        counts,
    } = std::mem::take(&mut *INSTRUMENTS.guard());
    let gauges = points(gauges, Value::AsDouble, interval);
    let peaks = points(peaks, Value::AsDouble, interval);
    let gauges = gauges
        .into_iter()
        .chain(peaks)
        .map(|(name, data_points)| Metric {
            name,
            data: Some(Data::Gauge(Gauge { data_points })),
            ..Default::default()
        });
    let counts = points(counts, Value::AsInt, interval)
        .into_iter()
        .map(|(name, points)| sum(&name, "", true, AggregationTemporality::Delta, points));
    let observers = OBSERVERS.guard();
    let observed = observers.iter().flat_map(|read| read(interval));
    gauges.chain(counts).chain(observed).collect()
}
