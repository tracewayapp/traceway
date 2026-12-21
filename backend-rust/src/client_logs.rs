use super::*;
use opentelemetry_proto::tonic::{
    collector::logs::v1::{
        ExportLogsPartialSuccess, ExportLogsServiceRequest, ExportLogsServiceResponse,
    },
    common::v1::any_value::Value as Field,
    logs::v1::LogRecord,
};
use prost::Message;
use std::collections::BTreeMap;

const WINDOW: Duration = Duration::from_secs(30);
const MAX_KEYS: usize = 65536;
const REVIEW: &str = "Client log volume exceeded: review this device or shared network";
const REJECTED: &str = "Client log rate limit exceeded; excess records discarded";

struct Bucket {
    start: Instant,
    ordinary: usize,
    priority: usize,
    flagged: bool,
}
impl Bucket {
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
    buckets: HashMap<(String, IpAddr), Bucket>,
}

impl Default for Limiter {
    fn default() -> Self {
        Self {
            limit: env::var("CLIENT_LOG_LIMIT_30S")
                .ok()
                .and_then(|v| v.parse().ok())
                .filter(|n| *n > 0)
                .unwrap_or(1000),
            swept: Instant::now(),
            buckets: HashMap::new(),
        }
    }
}
impl Limiter {
    fn admit(
        &mut self,
        project: &str,
        ip: IpAddr,
        counts: [usize; 3],
        now: Instant,
    ) -> ([usize; 3], bool, bool) {
        if now.duration_since(self.swept) >= WINDOW {
            self.buckets
                .retain(|_, b| now.duration_since(b.start) < WINDOW);
            self.swept = now;
        }
        let key = (project.to_owned(), ip.to_canonical());
        if self.buckets.len() >= MAX_KEYS && !self.buckets.contains_key(&key) {
            return ([0; 3], false, true);
        }
        let b = self.buckets.entry(key).or_insert_with(|| Bucket::new(now));
        if now.duration_since(b.start) >= WINDOW {
            *b = Bucket::new(now);
        }
        let lifecycle = counts[0].min(self.limit - b.priority);
        let exceptions = counts[1].min(self.limit - b.priority - lifecycle);
        let ordinary = counts[2].min(self.limit - b.ordinary);
        b.priority += lifecycle + exceptions;
        b.ordinary += ordinary;
        let allowed = [lifecycle, exceptions, ordinary];
        let flag = allowed != counts && !b.flagged;
        b.flagged |= flag;
        (allowed, flag, false)
    }
}

fn category(record: &LogRecord) -> usize {
    let name = if record.event_name.is_empty() {
        record
            .attributes
            .iter()
            .find(|kv| kv.key == "event.name")
            .and_then(|kv| kv.value.as_ref()?.value.as_ref())
            .and_then(|v| {
                if let Field::StringValue(s) = v {
                    Some(s.as_str())
                } else {
                    None
                }
            })
            .unwrap_or_default()
    } else {
        &record.event_name
    };
    match name {
        "session.start" | "session.end" | "traceway.session.update" => 0,
        "exception" => 1,
        _ => 2,
    }
}

#[derive(Default)]
pub struct Outcome {
    pub dropped: usize,
    pub saturated: bool,
    review: Option<BTreeMap<String, String>>,
    session: Option<String>,
}
pub fn throttle(
    app: &App,
    project: &str,
    ip: IpAddr,
    batch: &mut ExportLogsServiceRequest,
) -> Result<Outcome> {
    let mut counts = [0usize; 3];
    for r in batch
        .resource_logs
        .iter()
        .flat_map(|r| &r.scope_logs)
        .flat_map(|s| &s.log_records)
    {
        counts[category(r)] += 1;
    }
    if counts == [0; 3] {
        return Ok(Outcome::default());
    }
    let mut guard = app.client_logs.guard();
    let limit = guard.limit;
    let (mut allowed, flag, saturated) = guard.admit(project, ip, counts, Instant::now());
    drop(guard);
    let mut result = Outcome {
        dropped: counts.iter().sum::<usize>() - allowed.iter().sum::<usize>(),
        saturated,
        ..Default::default()
    };
    if result.dropped == 0 {
        return Ok(result);
    }
    for resource in &mut batch.resource_logs {
        for scope in &mut resource.scope_logs {
            scope.log_records.retain(|r| {
                let budget = &mut allowed[category(r)];
                if *budget > 0 {
                    *budget -= 1;
                    return true;
                }
                if flag && result.review.is_none() {
                    let mut fields = resource
                        .resource
                        .as_ref()
                        .map(|r| ingest::attrs(&r.attributes))
                        .unwrap_or_default();
                    let attrs = ingest::attrs(&r.attributes);
                    result.session = [&attrs, &fields]
                        .iter()
                        .find_map(|m| Uuid::parse_str(m.get("session.id")?).ok())
                        .map(|id| id.to_string());
                    fields.extend(attrs);
                    fields.retain(|k, v| {
                        !v.is_empty()
                            && matches!(
                                k.as_str(),
                                "device.id"
                                    | "device.model.name"
                                    | "service.instance.id"
                                    | "user.id"
                                    | "user_agent.original"
                            )
                    });
                    fields.insert("client.ip".into(), ip.to_canonical().to_string());
                    fields.insert(
                        "traceway.review.reason".into(),
                        "client_log_rate_limit".into(),
                    );
                    fields.insert("traceway.logs.dropped".into(), result.dropped.to_string());
                    fields.insert("traceway.logs.limit_30s".into(), limit.to_string());
                    result.review = Some(fields);
                }
                false
            });
        }
    }
    Ok(result)
}
impl Outcome {
    pub fn record(
        &self,
        rows: &telemetry::Inserts<'_>,
        project: &str,
        events: &monitor::Events<'_>,
    ) -> Result<()> {
        if let Some(fields) = self.review.as_ref().filter(|_| events.allowed()) {
            let hash = fingerprint::hash(REVIEW, true);
            rows.add(
                "exceptions_v2",
                issues::EXCEPTION,
                telemetry::params![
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
        }
        Ok(())
    }
    pub fn response(&self, protobuf: bool) -> Response {
        if protobuf {
            let partial_success = (self.dropped > 0).then(|| ExportLogsPartialSuccess {
                rejected_log_records: self.dropped as i64,
                error_message: REJECTED.into(),
            });
            return (
                [("content-type", "application/x-protobuf")],
                ExportLogsServiceResponse { partial_success }.encode_to_vec(),
            )
                .into_response();
        }
        Json(if self.dropped>0 {json!({"partialSuccess":{"rejectedLogRecords":self.dropped.to_string(),"errorMessage":REJECTED}})} else {json!({})}).into_response()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn separate_windows_and_single_review() {
        let mut l = Limiter {
            limit: 2,
            ..Default::default()
        };
        let t = Instant::now();
        let ip = "127.0.0.1".parse().unwrap();
        assert_eq!(l.admit("a", ip, [1, 2, 4], t), ([1, 1, 2], true, false));
        assert_eq!(
            l.admit("a", "::ffff:127.0.0.1".parse().unwrap(), [1, 0, 2], t),
            ([0; 3], false, false)
        );
        assert_eq!(l.admit("b", ip, [0, 1, 1], t), ([0, 1, 1], false, false));
        assert_eq!(
            l.admit("a", ip, [3, 0, 0], t + WINDOW),
            ([2, 0, 0], true, false)
        );
    }
}
