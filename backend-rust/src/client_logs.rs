//! How many log records a browser or an app may send. The upload token is public, so an address
//! that sends more than its share is cut off, and an issue names the device.

use std::{
    collections::{BTreeMap, HashMap},
    env, mem,
    net::IpAddr,
    time::{Duration, Instant},
};

use axum::{
    Json,
    http::header,
    response::{IntoResponse, Response},
};
use opentelemetry_proto::tonic::{
    collector::logs::v1::{
        ExportLogsPartialSuccess, ExportLogsServiceRequest, ExportLogsServiceResponse,
    },
    logs::v1::LogRecord,
};
use prost::Message;
use serde_json::json;
use uuid::Uuid;

use crate::{
    app::App,
    db::telemetry::{Inserts, params},
    error::Result,
    ingest,
    ingest::exceptions::source,
    notifications::Events,
    services::fingerprint,
    time::now,
    unwind::Lock,
};

const WINDOW: Duration = Duration::from_secs(30);
const MAX_ADDRESSES: usize = 65_536;
const DEFAULT_LIMIT: usize = 1000;
const REVIEW: &str = "Client log volume exceeded: review this device or shared network";
const REJECTED: &str = "Client log rate limit exceeded; excess records discarded";

type Attributes = BTreeMap<String, String>;

/// How many records of each `Class`.
type Counts = [usize; 3];

/// What a record is worth. Sessions and exceptions have an allowance of their own, sessions first,
/// so that chatty logging does not cost them.
#[derive(Clone, Copy)]
enum Class {
    Session,
    Exception,
    Other,
}

impl Class {
    fn of(record: &LogRecord) -> Self {
        let event = match record.event_name.as_str() {
            "" => ingest::string_attr(&record.attributes, "event.name"),
            event => event,
        };
        match event {
            "session.start" | "session.end" | "traceway.session.update" => Self::Session,
            "exception" => Self::Exception,
            _ => Self::Other,
        }
    }
}

/// What an address sent since `start`.
struct Usage {
    start: Instant,
    ordinary: usize,
    priority: usize,
    /// Its issue was already made.
    flagged: bool,
}

impl Usage {
    fn new(start: Instant) -> Self {
        Self {
            start,
            ordinary: 0,
            priority: 0,
            flagged: false,
        }
    }
}

pub struct Limiter {
    limit: usize,
    swept: Instant,
    usage: HashMap<(String, IpAddr), Usage>,
}

impl Default for Limiter {
    fn default() -> Self {
        let limit = env::var("CLIENT_LOG_LIMIT_30S").ok();
        let limit = limit.and_then(|limit| limit.parse().ok());
        Self {
            limit: limit.filter(|limit| *limit > 0).unwrap_or(DEFAULT_LIMIT),
            swept: Instant::now(),
            usage: HashMap::new(),
        }
    }
}

#[derive(Default, Debug, PartialEq)]
struct Admitted {
    counts: Counts,
    /// This is the first the window cuts off, which an issue should tell about.
    review: bool,
    /// Too many addresses send at once to follow one more.
    saturated: bool,
}

impl Limiter {
    fn admit(&mut self, project: &str, ip: IpAddr, counts: Counts, now: Instant) -> Admitted {
        let over = |usage: &Usage| now.duration_since(usage.start) >= WINDOW;
        if now.duration_since(self.swept) >= WINDOW {
            self.usage.retain(|_, usage| !over(usage));
            self.swept = now;
        }
        let key = (project.to_owned(), ip.to_canonical());
        if self.usage.len() >= MAX_ADDRESSES && !self.usage.contains_key(&key) {
            return Admitted {
                saturated: true,
                ..Default::default()
            };
        }
        let usage = self.usage.entry(key).or_insert_with(|| Usage::new(now));
        if over(usage) {
            *usage = Usage::new(now);
        }
        let [sessions, exceptions, ordinary] = counts;
        let sessions = sessions.min(self.limit - usage.priority);
        let exceptions = exceptions.min(self.limit - usage.priority - sessions);
        let ordinary = ordinary.min(self.limit - usage.ordinary);
        usage.priority += sessions + exceptions;
        usage.ordinary += ordinary;
        let admitted = [sessions, exceptions, ordinary];
        let review = admitted != counts && !usage.flagged;
        usage.flagged |= review;
        Admitted {
            counts: admitted,
            review,
            saturated: false,
        }
    }
}

/// What tells the device apart that sent too much.
fn review(about: &Attributes, ip: IpAddr, dropped: usize, limit: usize) -> Attributes {
    let known = [
        "device.id",
        "device.model.name",
        "service.instance.id",
        "user.id",
        "user_agent.original",
    ];
    let known = known.into_iter().filter_map(|key| {
        let value = about.get(key).filter(|value| !value.is_empty())?;
        Some((key, value.clone()))
    });
    let fields = known.chain([
        ("client.ip", ip.to_canonical().to_string()),
        ("traceway.review.reason", "client_log_rate_limit".into()),
        ("traceway.logs.dropped", dropped.to_string()),
        ("traceway.logs.limit_30s", limit.to_string()),
    ]);
    fields.map(|(key, value)| (key.into(), value)).collect()
}

/// The messages of one native report. An older SDK's messages share the allowance of the ordinary
/// log records an OpenTelemetry SDK sends from the same address.
#[derive(Default)]
pub struct Messages {
    left: usize,
    limit: usize,
    review: bool,
    pub outcome: Outcome,
}

impl Messages {
    pub fn admit(app: &App, project: &str, ip: IpAddr, count: usize) -> Self {
        if count == 0 {
            return Self::default();
        }
        let mut limiter = app.client_logs.guard();
        let admitted = limiter.admit(project, ip, [0, 0, count], Instant::now());
        let left = admitted.counts[Class::Other as usize];
        Self {
            left,
            limit: limiter.limit,
            review: admitted.review,
            outcome: Outcome {
                dropped: count - left,
                saturated: admitted.saturated,
                ..Default::default()
            },
        }
    }

    /// Whether the next message is stored. The first one that is not names the device to review.
    pub fn keep(&mut self, ip: IpAddr, session: Option<&str>, about: &Attributes) -> bool {
        if self.left > 0 {
            self.left -= 1;
            return true;
        }
        if mem::take(&mut self.review) {
            let session = session.and_then(|id| Uuid::parse_str(id).ok());
            self.outcome.session = session.map(|id| id.to_string());
            self.outcome.review = Some(review(about, ip, self.outcome.dropped, self.limit));
        }
        false
    }
}

/// What became of the records of an upload.
#[derive(Default)]
pub struct Outcome {
    pub dropped: usize,
    pub saturated: bool,
    /// The attributes of the issue to make, and the session it is linked to.
    review: Option<Attributes>,
    session: Option<String>,
}

pub fn records(batch: &ExportLogsServiceRequest) -> impl Iterator<Item = &LogRecord> {
    let resources = batch.resource_logs.iter();
    resources
        .flat_map(|resource| &resource.scope_logs)
        .flat_map(|scope| &scope.log_records)
}

/// Takes out of `batch` what is over the limit of its sender.
pub fn throttle(
    app: &App,
    project: &str,
    ip: IpAddr,
    batch: &mut ExportLogsServiceRequest,
) -> Outcome {
    let mut counts = Counts::default();
    for record in records(batch) {
        counts[Class::of(record) as usize] += 1;
    }
    let total: usize = counts.iter().sum();
    if total == 0 {
        return Outcome::default();
    }
    let (mut admitted, limit) = {
        let mut limiter = app.client_logs.guard();
        let admitted = limiter.admit(project, ip, counts, Instant::now());
        (admitted, limiter.limit)
    };
    let mut outcome = Outcome {
        dropped: total - admitted.counts.iter().sum::<usize>(),
        saturated: admitted.saturated,
        ..Default::default()
    };
    if outcome.dropped == 0 {
        return outcome;
    }
    for resource in &mut batch.resource_logs {
        let about = resource.resource.as_ref();
        let about = about.map_or(&[][..], |resource| &resource.attributes);
        for scope in &mut resource.scope_logs {
            scope.log_records.retain(|record| {
                let left = &mut admitted.counts[Class::of(record) as usize];
                if *left > 0 {
                    *left -= 1;
                    return true;
                }
                if mem::take(&mut admitted.review) {
                    let mut fields = ingest::attrs(about);
                    fields.extend(ingest::attrs(&record.attributes));
                    outcome.session = source::session_id(&[&record.attributes, about]);
                    outcome.review = Some(review(&fields, ip, outcome.dropped, limit));
                }
                false
            });
        }
    }
    outcome
}

impl Outcome {
    /// Stores the issue that names the device, if there is one to make.
    pub fn record(&self, rows: &Inserts, project: &str, events: &Events) -> Result<()> {
        let Some(fields) = self.review.as_ref().filter(|_| events.allowed()) else {
            return Ok(());
        };
        let hash = fingerprint::hash(REVIEW, true);
        rows.add(
            "exceptions_v2",
            source::EXCEPTION,
            params![
                Uuid::new_v4().to_string(),
                project,
                "",
                "",
                "",
                hash,
                REVIEW,
                now(),
                json!(fields),
                "",
                "",
                true,
                self.session
            ],
        )?;
        events.add(hash, REVIEW, "", true);
        Ok(())
    }

    /// The answer to an OpenTelemetry upload, which says how much of it was not stored.
    pub fn answer(&self, protobuf: bool) -> Response {
        if self.dropped == 0 {
            return ingest::accepted(protobuf);
        }
        if protobuf {
            let answer = ExportLogsServiceResponse {
                partial_success: Some(ExportLogsPartialSuccess {
                    rejected_log_records: self.dropped as i64,
                    error_message: REJECTED.into(),
                }),
            };
            let content = [(header::CONTENT_TYPE, "application/x-protobuf")];
            return (content, answer.encode_to_vec()).into_response();
        }
        Json(json!({"partialSuccess": {
            "rejectedLogRecords": self.dropped.to_string(),
            "errorMessage": REJECTED,
        }}))
        .into_response()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_address_has_one_allowance_per_window() {
        let mut limiter = Limiter {
            limit: 2,
            ..Default::default()
        };
        let start = Instant::now();
        let mut admit = |project: &str, ip: &str, counts, at| {
            let admitted = limiter.admit(project, ip.parse().unwrap(), counts, at);
            assert!(!admitted.saturated);
            (admitted.counts, admitted.review)
        };
        let ip = "127.0.0.1";
        assert_eq!(admit("a", ip, [1, 2, 4], start), ([1, 1, 2], true));
        let mapped = "::ffff:127.0.0.1";
        assert_eq!(admit("a", mapped, [1, 0, 2], start), ([0; 3], false));
        assert_eq!(admit("b", ip, [0, 1, 1], start), ([0, 1, 1], false));
        assert_eq!(admit("a", ip, [3, 0, 0], start + WINDOW), ([2, 0, 0], true));
    }
}
