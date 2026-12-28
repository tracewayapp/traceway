//! OTLP trace uploads: every span is stored, and some also as an endpoint request, a task run, an
//! AI call or an issue.

pub mod classify;
pub mod columns;

use std::{
    collections::{BTreeMap, BTreeSet, HashMap, HashSet},
    sync::atomic::Ordering::Relaxed,
    time::Instant,
};

use chrono::Utc;
use opentelemetry_proto::tonic::{
    collector::trace::v1::ExportTraceServiceRequest,
    common::v1::{InstrumentationScope, KeyValue},
    trace::v1::{ResourceSpans, ScopeSpans, Span},
};
use prost::{
    Message,
    encoding::{self, WireType},
};
use serde_json::{Value, json};
use uuid::Uuid;

use super::spans::{
    classify::{
        Endpoint, Healthchecks, Index, Key, Promoted, carries_exception, from_browser_sdk, index,
        int_attr, is_streaming, key, promoted, valid_ids,
    },
    columns::{column, events, links, metadata},
};
use crate::{
    app::App,
    db::telemetry::{Inserts, Target},
    error::{Result, internal},
    ext::Upload,
    ingest::{
        ai::{CallData, Matcher, Payload, is_model, upload as store_payloads},
        attrs,
        exceptions::{
            source::Source,
            stacks::{Resolved, Stacks},
        },
        otel_id, otel_time, stored_attrs, string_attr,
    },
    models::project::TokenProject,
    monitoring, notifications,
    notifications::Events,
    repositories::{
        telemetry::{
            endpoints::{self, NewRequest},
            spans::{self, LIMITS_DAYS, NewSpan},
            tasks::{self, NewRun},
        },
        transactional::projects,
    },
    sdk::progress::Captures,
    time::now,
};

/// How many daily partitions ClickHouse takes in one insert, and in how many inserts an upload is
/// stored at most. Spans of days past the last insert are refused.
const DAYS_PER_INSERT: usize = 100;
const INSERTS: usize = 8;
const SECONDS_PER_DAY: u64 = 86_400;
const NANOS: u64 = 1_000_000_000;

/// How many spans of an upload were not stored.
pub struct Unstored {
    /// Their ids are not valid.
    pub rejected: i64,
    /// They are of more days than an upload may span.
    pub refused: i64,
}

pub fn export(
    app: &App,
    project: &TokenProject,
    batch: ExportTraceServiceRequest,
    upload: &Upload,
) -> Result<Unstored> {
    let started = Instant::now();
    let kept = upload.allowed.data;
    let TokenProject { id, client, .. } = project;
    let client = *client;
    let calls_models = !client && kept && spans(&batch).any(is_model);
    let days = Days::of(spans(&batch));
    let mut export = Export {
        app,
        project: id,
        namespace: Uuid::parse_str(id).map_err(internal)?,
        symbols_enabled: project.symbols,
        resolved: Resolved::default(),
        client,
        kept,
        upload,
        removed: if client {
            HashSet::new()
        } else {
            healthy_healthchecks(app, id, &batch)?
        },
        matcher: calls_models.then(|| Matcher::load(app, id)).transpose()?,
        events: Events::new(upload),
        captures: Captures::default(),
        ingested: now(),
        ai_calls: vec![],
        payloads: vec![],
        rejected: 0,
        refused: 0,
    };
    export.look_up_stacks(&batch);
    // Whether an issue is new shows only once the uploads before are stored.
    let only_appends = !spans(&batch).any(carries_exception);
    for insert in 0..days.inserts() {
        match only_appends {
            true => app.append(&[], |target| export.insert(target, &batch, &days, insert)),
            false => app.write(&[], |transaction| {
                export.insert(transaction.into(), &batch, &days, insert)?;
                export.events.before_commit(transaction, id);
                Ok(())
            }),
        }?;
    }
    store_payloads(export.payloads);
    // One transaction stores the tables together, so each took as long as all.
    let stored = format!("{:.1}", started.elapsed().as_secs_f64() * 1000.);
    for table in ["spans", "endpoints", "tasks", "exceptions", "ai_traces"] {
        if table != "ai_traces" || !export.ai_calls.is_empty() {
            monitoring::request_attr(&format!("ingest.traces.{table}.store_ms"), &stored);
        }
    }
    export.captures.commit(app, id);
    export.events.publish(app, id);
    if let Err(error) = notifications::rules::ai(app, id, export.ai_calls) {
        monitoring::capture_error("AI notification failed", &error);
    }
    let refused = export.refused;
    if refused > 0 {
        let limit = DAYS_PER_INSERT * INSERTS;
        monitoring::capture(format!(
            "otel span insert: rejected {refused} spans, one request spans more than {limit} daily partitions"
        ));
    }
    Ok(Unstored {
        rejected: export.rejected,
        refused,
    })
}

pub fn spans(batch: &ExportTraceServiceRequest) -> impl Iterator<Item = &Span> {
    let resources = batch.resource_spans.iter();
    resources
        .flat_map(|resource| &resource.scope_spans)
        .flat_map(|group| &group.spans)
}

/// The spans of `batch` that a project which drops its healthy healthchecks does not store.
fn healthy_healthchecks<'a>(
    app: &App,
    project: &str,
    batch: &'a ExportTraceServiceRequest,
) -> Result<HashSet<Key<'a>>> {
    let (enabled, paths): (bool, Value) = app.known.probes.or_last(project, || {
        let db = app.lookup()?;
        Ok(projects::healthchecks(&db, project)?)
    })?;
    if !enabled {
        return Ok(HashSet::new());
    }
    let paths = serde_json::from_value(paths).unwrap_or_default();
    let (removed, healthy) = Healthchecks { paths }.healthy(batch);
    if healthy > 0 {
        monitoring::count(
            "traceway.ingest.healthchecks_dropped",
            healthy as i64,
            &[("signal", "traces")],
        );
    }
    Ok(removed)
}

/// Which insert the spans of each day go into. Only ClickHouse needs more than one.
struct Days(HashMap<u64, usize>);

impl Days {
    fn of<'a>(spans: impl Iterator<Item = &'a Span>) -> Self {
        if !LIMITS_DAYS {
            return Self(HashMap::new());
        }
        let days: BTreeSet<_> = spans.filter(|span| valid_ids(span)).map(day).collect();
        let days = days.into_iter().enumerate();
        Self(days.map(|(at, day)| (day, at / DAYS_PER_INSERT)).collect())
    }

    fn inserts(&self) -> usize {
        self.0.values().max().map_or(1, |last| last + 1)
    }

    fn insert_of(&self, span: &Span) -> usize {
        self.0.get(&day(span)).copied().unwrap_or_default()
    }
}

/// A time in nanoseconds as it is stored, unless it is missing or later than any store can hold.
pub fn storable_time(start: u64) -> Option<String> {
    (1..=u64::from(u32::MAX) * NANOS)
        .contains(&start)
        .then(|| otel_time(start))
}

/// The daily partition a span lands in: one without a usable time is stored under the current one.
fn day(span: &Span) -> u64 {
    let start = span.start_time_unix_nano;
    let seconds = match storable_time(start) {
        Some(_) => start / NANOS,
        None => Utc::now().timestamp() as u64,
    };
    seconds / SECONDS_PER_DAY
}

/// The encoded fields before and after the scope of a `ResourceSpans`, or the span of a `ScopeSpans`,
/// which are the same for all spans that came with them.
struct Around {
    before: Vec<u8>,
    after: Vec<u8>,
}

impl Around {
    fn of(about: &Option<impl Message>, schema_url: &String) -> Self {
        let (mut before, mut after) = (vec![], vec![]);
        if let Some(about) = about {
            encoding::message::encode(1, about, &mut before);
        }
        if !schema_url.is_empty() {
            encoding::string::encode(3, schema_url, &mut after);
        }
        Self { before, after }
    }
}

/// A `ResourceSpans` of one span.
fn envelope(resource: &Around, scope: &Around, span: &Span) -> Vec<u8> {
    let size = scope.before.len() + encoding::message::encoded_len(2, span) + scope.after.len();
    let mut otlp = Vec::with_capacity(resource.before.len() + size + 16 + resource.after.len());
    otlp.extend_from_slice(&resource.before);
    encoding::encode_key(2, WireType::LengthDelimited, &mut otlp);
    encoding::encode_varint(size as u64, &mut otlp);
    otlp.extend_from_slice(&scope.before);
    encoding::message::encode(2, span, &mut otlp);
    otlp.extend_from_slice(&scope.after);
    otlp.extend_from_slice(&resource.after);
    otlp
}

/// What sent spans, and how it is stored with them.
struct Origin<'a> {
    resource: &'a ResourceSpans,
    raw: &'a [KeyValue],
    attributes: BTreeMap<String, String>,
    service: &'a str,
    version: &'a str,
    from_browser: bool,
    index: Index<'a>,
    json: String,
    otlp: Around,
}

impl<'a> Origin<'a> {
    fn of(resource: &'a ResourceSpans) -> Result<Self> {
        let about = resource.resource.as_ref();
        let raw = about.map(|about| &*about.attributes).unwrap_or_default();
        let dropped = about.map_or(0, |about| about.dropped_attributes_count);
        let version = match string_attr(raw, "service.version") {
            "" => string_attr(raw, "cloudflare.script_version.id")
                .rsplit_once('-')
                .map_or("", |(_, version)| version),
            version => version,
        };
        Ok(Self {
            resource,
            raw,
            attributes: attrs(raw),
            service: string_attr(raw, "service.name"),
            version,
            from_browser: from_browser_sdk(raw),
            index: index(resource),
            json: column(&metadata(raw, dropped))?,
            otlp: Around::of(&resource.resource, &resource.schema_url),
        })
    }
}

/// The library that made spans.
struct Scope<'a> {
    group: &'a ScopeSpans,
    about: InstrumentationScope,
    json: String,
    otlp: Around,
}

impl<'a> Scope<'a> {
    fn of(group: &'a ScopeSpans) -> Result<Self> {
        let about = group.scope.clone().unwrap_or_default();
        let mut json = metadata(&about.attributes, about.dropped_attributes_count);
        for (key, text) in [("name", &about.name), ("version", &about.version)] {
            if !text.is_empty() {
                json[key] = json!(text);
            }
        }
        Ok(Self {
            group,
            json: column(&json)?,
            about,
            otlp: Around::of(&group.scope, &group.schema_url),
        })
    }
}

/// One upload on its way into storage.
struct Export<'a> {
    app: &'a App,
    project: &'a str,
    /// The project again, from which the ids of its records are derived.
    namespace: Uuid,
    symbols_enabled: bool,
    resolved: Resolved,
    /// Whether the project is a browser's or an app's, whose spans are never promoted.
    client: bool,
    /// Whether the plan still stores spans.
    kept: bool,
    upload: &'a Upload,
    removed: HashSet<Key<'a>>,
    matcher: Option<Matcher>,
    events: Events<'a>,
    captures: Captures,
    ingested: String,
    ai_calls: Vec<Value>,
    payloads: Vec<Payload>,
    rejected: i64,
    refused: i64,
}

impl Export<'_> {
    fn stacks<'a>(&'a self, resource: &'a [KeyValue], scope: &'a str) -> Stacks<'a> {
        Stacks {
            resolved: &self.resolved,
            symbols_enabled: self.symbols_enabled,
            project: self.project,
            scope,
            resource,
        }
    }

    fn look_up_stacks(&self, batch: &ExportTraceServiceRequest) {
        if !self.events.allowed() {
            return;
        }
        for resource in &batch.resource_spans {
            let about = resource.resource.as_ref();
            let raw = about.map(|about| &*about.attributes).unwrap_or_default();
            for group in &resource.scope_spans {
                let scope = group.scope.as_ref().map_or("", |scope| &scope.name);
                let stacks = self.stacks(raw, scope);
                for span in &group.spans {
                    if valid_ids(span) && !self.removed.contains(&key(span)) {
                        stacks.look_up_span(span);
                    }
                }
            }
        }
    }

    /// The spans of `batch` that belong into one of its inserts.
    fn insert(
        &mut self,
        target: Target,
        batch: &ExportTraceServiceRequest,
        days: &Days,
        insert: usize,
    ) -> Result<()> {
        let rows = Inserts::new(target);
        for resource in &batch.resource_spans {
            let origin = Origin::of(resource)?;
            for group in &resource.scope_spans {
                let scope = Scope::of(group)?;
                for span in &group.spans {
                    if !valid_ids(span) {
                        self.rejected += i64::from(insert == 0);
                    } else if days.insert_of(span) == insert && !self.removed.contains(&key(span)) {
                        if insert < INSERTS {
                            self.store(&rows, &origin, &scope, span)?;
                        } else {
                            self.refused += 1;
                        }
                    }
                }
            }
        }
        Ok(rows.finish()?)
    }

    fn store(&mut self, rows: &Inserts, origin: &Origin, scope: &Scope, span: &Span) -> Result<()> {
        let trace_id = otel_id(&span.trace_id, 16);
        let span_id = otel_id(&span.span_id, 8);
        let parent_id = otel_id(&span.parent_span_id, 8);
        let (start, end) = (span.start_time_unix_nano, span.end_time_unix_nano);
        let at = storable_time(start).unwrap_or_else(|| {
            self.app.health.span_fallback.fetch_add(1, Relaxed);
            self.ingested.clone()
        });
        let duration = i64::try_from(end.saturating_sub(start)).unwrap_or(i64::MAX);
        let status = span.status.clone().unwrap_or_default();
        let mut attributes = attrs(&span.attributes);
        if self.kept {
            self.captures.observe(&attributes);
        }
        attributes.remove("exception.stacktrace");
        if self.kept {
            let Origin {
                resource, service, ..
            } = origin;
            let Scope { group, about, .. } = scope;
            spans::insert(
                rows,
                NewSpan {
                    project: self.project,
                    trace: &trace_id,
                    id: &span_id,
                    parent: &parent_id,
                    name: &span.name,
                    kind: span.kind,
                    status_code: status.code,
                    status_message: &status.message,
                    service,
                    scope_name: &about.name,
                    scope_version: &about.version,
                    start,
                    end,
                    duration,
                    recorded_at: &at,
                    trace_state: &span.trace_state,
                    flags: span.flags,
                    dropped_attributes: span.dropped_attributes_count,
                    dropped_events: span.dropped_events_count,
                    dropped_links: span.dropped_links_count,
                    resource_schema_url: &resource.schema_url,
                    scope_schema_url: &group.schema_url,
                    attributes: json!(stored_attrs(&span.attributes)),
                    resource: &origin.json,
                    scope: &scope.json,
                    events: events(&span.events)?,
                    links: links(&span.links)?,
                    otlp: envelope(&origin.otlp, &scope.otlp, span),
                },
            )?;
        }

        let kind = if self.client || origin.from_browser {
            None
        } else {
            promoted(span, &origin.index)
        };
        if kind.is_none() && !carries_exception(span) {
            return Ok(());
        }
        let id = Uuid::new_v5(
            &self.namespace,
            &[span.trace_id.as_slice(), &span.span_id].concat(),
        )
        .to_string();
        let client_ip = match string_attr(&span.attributes, "client.address") {
            "" => string_attr(&span.attributes, "net.peer.ip"),
            address => address,
        };
        match kind {
            Some(Promoted::Endpoint) if self.kept => {
                let Endpoint { name, status } = Endpoint::of(span);
                let size = int_attr(&span.attributes, "http.response.body.size")
                    .or_else(|| int_attr(&span.attributes, "http.response_content_length"))
                    .unwrap_or_default() as i32;
                self.upload.endpoint();
                endpoints::insert(
                    rows,
                    NewRequest {
                        id: &id,
                        project: self.project,
                        trace: &trace_id,
                        span: &span_id,
                        parent: Some(&parent_id),
                        endpoint: &name,
                        duration,
                        recorded_at: &at,
                        status,
                        body_size: size,
                        client_ip,
                        attributes: json!(attributes),
                        version: origin.version,
                        server: origin.service,
                        is_stream: is_streaming(&span.attributes, status),
                    },
                )?;
            }
            Some(Promoted::Task) if self.kept => {
                self.upload.task();
                tasks::insert(
                    rows,
                    NewRun {
                        id: &id,
                        project: self.project,
                        trace: &trace_id,
                        span: &span_id,
                        parent: Some(&parent_id),
                        task: &span.name,
                        duration,
                        recorded_at: &at,
                        client_ip,
                        attributes: json!(attributes),
                        version: origin.version,
                        server: origin.service,
                    },
                )?;
            }
            Some(Promoted::AiTrace) => {
                if let Some(matcher) = &self.matcher {
                    let call = CallData {
                        project: self.project,
                        uuid: &id,
                        trace: &trace_id,
                        span: &span_id,
                        parent: &parent_id,
                        at: &at,
                        duration,
                        status: status.code,
                        resource: origin.raw,
                        service: origin.service,
                        version: origin.version,
                        matcher,
                    };
                    let call = call.store(rows, span, &attributes, &mut self.payloads)?;
                    self.ai_calls.push(call);
                }
            }
            _ => {}
        }
        Source {
            stacks: self.stacks(origin.raw, &scope.about.name),
            client: self.client,
            events: &self.events,
            project: self.project,
            trace: &trace_id,
            span: &span_id,
            resource: &origin.attributes,
            resource_raw: origin.raw,
            version: origin.version,
        }
        .span_events(
            rows,
            span,
            kind.map(Promoted::trace_type).unwrap_or_default(),
            &attributes,
        )
    }
}

#[cfg(test)]
mod tests {
    use opentelemetry_proto::tonic::resource::v1::Resource;

    use super::*;

    #[test]
    fn an_envelope_is_the_message_of_one_span() {
        let resources = [None, Some(Resource::default())];
        for (resource, schema_url) in resources.into_iter().zip(["", "https://schema"]) {
            let span = Span {
                trace_id: vec![1; 16],
                name: "x".repeat(300),
                ..Default::default()
            };
            let scope = resource.is_some().then(|| InstrumentationScope {
                name: "library".into(),
                ..Default::default()
            });
            let whole = ResourceSpans {
                resource,
                schema_url: schema_url.into(),
                scope_spans: vec![ScopeSpans {
                    scope,
                    schema_url: schema_url.into(),
                    spans: vec![span.clone()],
                }],
            };
            let around = Around::of(&whole.resource, &whole.schema_url);
            let group = &whole.scope_spans[0];
            let inner = Around::of(&group.scope, &group.schema_url);
            assert_eq!(envelope(&around, &inner, &span), whole.encode_to_vec());
        }
    }
}
