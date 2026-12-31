//! How much telemetry arrives, and what becomes of it.

use std::{
    sync::{
        Mutex,
        atomic::{AtomicI64, Ordering},
    },
    time::Duration,
};

use chrono::Utc;

use super::{
    metrics::{count, gauge, max},
    span::request_attr,
};
use crate::unwind::Lock;

/// Uploads of telemetry. Their statements get no spans, as there would be as many as the customers'.
pub const ROUTES: [&str; 7] = [
    "/api/report",
    "/api/recordings",
    "/api/profiles/ingest",
    "/api/otel/v1/traces",
    "/api/otel/v1/metrics",
    "/api/otel/v1/logs",
    "/api/otel/v1development/profiles",
];

const SECONDS: usize = 30;

#[derive(Default, Clone, Copy)]
struct Volume {
    received: usize,
    accepted: usize,
    dropped: usize,
    saturated: usize,
    failures: usize,
}

impl Volume {
    const NONE: Self = Self {
        received: 0,
        accepted: 0,
        dropped: 0,
        saturated: 0,
        failures: 0,
    };

    fn add(&mut self, other: Self) {
        self.received += other.received;
        self.accepted += other.accepted;
        self.dropped += other.dropped;
        self.saturated += other.saturated;
        self.failures += other.failures;
    }
}

/// The volume of each of the last seconds, and which second that is.
static RECENT: Mutex<[(i64, Volume); SECONDS]> = Mutex::new([(0, Volume::NONE); SECONDS]);
static IN_FLIGHT: AtomicI64 = AtomicI64::new(0);

fn add(volume: Volume) {
    let now = Utc::now().timestamp();
    let slot = &mut RECENT.guard()[now as usize % SECONDS];
    if slot.0 != now {
        *slot = (now, Volume::NONE);
    }
    slot.1.add(volume);
}

pub fn logs_received(received: usize) {
    add(Volume {
        received,
        ..Volume::NONE
    });
    count("traceway.ingest.logs.received", received as i64, &[]);
}

pub fn logs_accepted(accepted: usize) {
    add(Volume {
        accepted,
        ..Volume::NONE
    });
    count("traceway.ingest.logs.accepted", accepted as i64, &[]);
}

pub fn logs_dropped(dropped: usize, saturated: bool) {
    add(Volume {
        dropped,
        saturated: saturated.into(),
        ..Volume::NONE
    });
    count("traceway.ingest.logs.dropped", dropped as i64, &[]);
}

/// An upload that is being handled.
pub struct Ingesting(());

pub fn ingesting() -> Ingesting {
    IN_FLIGHT.fetch_add(1, Ordering::Relaxed);
    Ingesting(())
}

impl Drop for Ingesting {
    fn drop(&mut self) {
        IN_FLIGHT.fetch_sub(1, Ordering::Relaxed);
    }
}

/// Counts an answered upload.
pub fn ingest_outcome(route: &str, status: u16, elapsed: Duration) {
    if status >= 400 {
        add(Volume {
            failures: 1,
            ..Volume::NONE
        });
    }
    let class = format!("{}xx", status / 100);
    let tags = [("route", route), ("status_class", class.as_str())];
    count("traceway.ingest.requests", 1, &tags);
    max(
        "traceway.ingest.request.duration_ms",
        millis(elapsed),
        &tags,
    );
}

/// Reports one batch of rows: the time to read them from the upload, the time to store them, how many
/// there were and how many bytes they came in.
pub fn ingest_batch(
    signal: &str,
    table: &str,
    convert: Duration,
    insert: Duration,
    rows: usize,
    bytes: usize,
) {
    let (convert, insert) = (millis(convert), millis(insert));
    for (key, value) in [
        ("convert_ms", format!("{convert:.1}")),
        ("store_ms", format!("{insert:.1}")),
        ("rows", rows.to_string()),
    ] {
        request_attr(&format!("ingest.{table}.{key}"), &value);
    }
    let tags = [("signal", signal), ("table", table)];
    count("traceway.ingest.batches", 1, &tags);
    count("traceway.ingest.rows", rows as i64, &tags);
    max("traceway.ingest.batch.convert_ms", convert, &tags);
    max("traceway.ingest.batch.insert_ms", insert, &tags);
    max("traceway.ingest.batch.size", rows as f64, &tags);
    max("traceway.ingest.batch.bytes", bytes as f64, &tags);
}

fn millis(duration: Duration) -> f64 {
    duration.as_secs_f64() * 1000.
}

/// Reports the last 30 seconds.
pub fn report() {
    let now = Utc::now().timestamp();
    let mut total = Volume::NONE;
    for (second, volume) in *RECENT.guard() {
        if (now - SECONDS as i64 + 1..=now).contains(&second) {
            total.add(volume);
        }
    }
    for (name, value) in [
        ("traceway.ingest.logs.received_30s", total.received),
        ("traceway.ingest.logs.accepted_30s", total.accepted),
        ("traceway.ingest.logs.dropped_30s", total.dropped),
        (
            "traceway.ingest.logs.limiter_saturated_30s",
            total.saturated,
        ),
        ("traceway.ingest.failures_30s", total.failures),
    ] {
        gauge(name, value as f64);
    }
    gauge(
        "traceway.ingest.in_flight",
        IN_FLIGHT.load(Ordering::Relaxed) as f64,
    );
}
