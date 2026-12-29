//! OTLP trace uploads: every span is stored, and some also as an endpoint request, a task run, an
//! AI call or an issue.

pub mod classify;
pub mod columns;

use std::{
    cell::OnceCell,
    collections::{BTreeMap, BTreeSet, HashMap},
    mem,
    sync::atomic::Ordering::Relaxed,
    time::Instant,
};

use chrono::{DateTime, Utc};
use hashbrown::HashSet;
use serde_json::{Value, json};
use uuid::Uuid;

use super::spans::{
    classify::{
        Endpoint, Healthchecks, Index, Key, Promoted, carries_exception, from_browser_sdk,
        int_attr, is_streaming, key, promoted, valid_ids,
    },
    columns::{column, events, links, metadata},
};
use crate::{
    app::App,
    db::telemetry::{Common, Field, Inserts, Map, Otlp, Target, Underway},
    error::{Result, internal},
    ext::Upload,
    ingest::{
        Orders,
        ai::{CallData, Matcher, Payload, is_model, upload as store_payloads},
        are_plain, attrs,
        exceptions::{
            STACK,
            source::Source,
            stacks::{Resolved, Stacks},
        },
        fields, now_nanos, otel_id, otel_nanos, stored_attrs, string_attr,
    },
    models::{
        otlp::{
            InstrumentationScope, KeyValue, ResourceSpans, ScopeSpans, Span, TracesRequest,
            around_items,
        },
        project::TokenProject,
    },
    monitoring, notifications,
    notifications::Events,
    repositories::{
        telemetry::{
            endpoints::{self, NewRequest, Server},
            spans::{self, LIMITS_DAYS, NewSpan, Tracer},
            tasks::{self, NewRun},
        },
        transactional::projects,
    },
    sdk::progress::{CAPTURE_IDS, Captures},
    time::stamp,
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

/// Spans that were written.
pub struct Exported {
    pub unstored: Unstored,
    pub stored: Underway,
    begun: Instant,
    calls_models: bool,
}

impl Exported {
    /// Notes how long it took to store them, once they are.
    pub fn note_time(&self) {
        // One transaction stores the tables together, so each took as long as all.
        let stored = format!("{:.1}", self.begun.elapsed().as_secs_f64() * 1000.);
        for table in ["spans", "endpoints", "tasks", "exceptions", "ai_traces"] {
            if table != "ai_traces" || self.calls_models {
                monitoring::request_attr(&format!("ingest.traces.{table}.store_ms"), &stored);
            }
        }
    }
}

pub fn export(
    app: &App,
    project: &TokenProject,
    batch: &TracesRequest,
    upload: &Upload,
) -> Result<Exported> {
    let begun = Instant::now();
    let kept = upload.allowed.data;
    let TokenProject { id, client, .. } = project;
    let client = *client;
    let calls_models = !client && kept && spans(batch).any(is_model);
    let days = Days::of(spans(batch));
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
            healthy_healthchecks(app, id, batch)?
        },
        matcher: calls_models.then(|| Matcher::load(app, id)).transpose()?,
        events: Events::new(upload),
        captures: Captures::default(),
        ingested: now_nanos(),
        ai_calls: vec![],
        payloads: vec![],
        rejected: 0,
        refused: 0,
    };
    export.look_up_stacks(batch);
    // Whether an issue is new shows only once the uploads before are stored.
    let only_appends = !spans(batch).any(carries_exception);
    let mut stored = Underway::default();
    for insert in 0..days.inserts() {
        mem::take(&mut stored).wait()?;
        if only_appends {
            let write = |target: Target| export.insert(target, batch, &days, insert);
            stored = app.append_later(&[], write)?.1;
        } else {
            app.write(&[], |transaction| {
                export.insert(transaction.into(), batch, &days, insert)?;
                export.events.before_commit(transaction, id);
                Ok(())
            })?;
        }
    }
    let calls_models = !export.ai_calls.is_empty();
    // The rest is about spans that are stored.
    if calls_models || !export.payloads.is_empty() || !export.captures.is_empty() {
        mem::take(&mut stored).wait()?;
    }
    store_payloads(export.payloads);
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
    Ok(Exported {
        unstored: Unstored {
            rejected: export.rejected,
            refused,
        },
        stored,
        begun,
        calls_models,
    })
}

pub fn spans<'a>(batch: &'a TracesRequest<'a>) -> impl Iterator<Item = &'a Span<'a>> {
    let resources = batch.resource_spans.iter();
    resources
        .flat_map(|resource| &resource.scope_spans)
        .flat_map(|group| &group.spans)
}

/// The spans of `batch` that a project which drops its healthy healthchecks does not store.
fn healthy_healthchecks<'a>(
    app: &App,
    project: &str,
    batch: &'a TracesRequest<'a>,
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
    fn of<'a>(spans: impl Iterator<Item = &'a Span<'a>>) -> Self {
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
pub fn storable_time(start: u64) -> Option<i64> {
    (1..=u64::from(u32::MAX) * NANOS)
        .contains(&start)
        .then(|| otel_nanos(start))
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

/// What sent spans, and how it is stored with them.
struct Origin<'a> {
    raw: &'a [KeyValue<'a>],
    fields: OnceCell<BTreeMap<String, String>>,
    service: &'a str,
    version: &'a str,
    from_browser: bool,
    index: Index<'a>,
    json: String,
    /// The message without its scopes.
    otlp: [&'a [u8]; 2],
}

impl<'a> Origin<'a> {
    fn of(resource: &'a ResourceSpans<'a>) -> Result<Self> {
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
            raw,
            fields: OnceCell::new(),
            service: string_attr(raw, "service.name"),
            version,
            from_browser: from_browser_sdk(raw),
            index: Index::of(resource),
            json: column(&metadata(raw, dropped))?,
            otlp: around(resource.raw)?,
        })
    }

    fn fields(&self) -> &BTreeMap<String, String> {
        self.fields.get_or_init(|| fields(self.raw))
    }
}

fn around(message: &[u8]) -> Result<[&[u8]; 2]> {
    around_items(message).map_err(|_| internal("a message that was read is none"))
}

/// The library that made spans.
struct Scope<'a> {
    name: &'a str,
    version: &'a str,
    json: String,
    /// The message without its spans.
    otlp: [&'a [u8]; 2],
}

impl<'a> Scope<'a> {
    fn of(group: &'a ScopeSpans<'a>) -> Result<Self> {
        let unnamed = InstrumentationScope::default();
        let about = group.scope.as_ref().unwrap_or(&unnamed);
        let mut json = metadata(&about.attributes, about.dropped_attributes_count);
        for (key, text) in [("name", about.name), ("version", about.version)] {
            if !text.is_empty() {
                json[key] = json!(text);
            }
        }
        Ok(Self {
            json: column(&json)?,
            name: about.name,
            version: about.version,
            otlp: around(group.raw)?,
        })
    }
}

/// A scope with its resource, and what all of its rows say of them.
struct Tracing<'r, 'a> {
    origin: &'r Origin<'a>,
    /// For the rows of endpoints and tasks.
    server: &'r Common<'r>,
    scope: &'r Scope<'a>,
    /// For those of spans.
    tracer: &'r Common<'r>,
}

/// The attributes of a span as texts, in room that the next span uses again.
struct Texts<'a> {
    orders: Orders<'a>,
    /// How they are shown with what the span is promoted to.
    shown: Map<'a>,
    /// How they are stored with the span itself, unless it is the same.
    stored: Option<Map<'a>>,
}

impl Default for Texts<'_> {
    fn default() -> Self {
        Self {
            orders: Orders::new(&[STACK]),
            shown: Map::default(),
            stored: None,
        }
    }
}

impl<'a> Texts<'a> {
    fn of(&mut self, attributes: &[KeyValue<'a>]) {
        self.stored = None;
        if !are_plain(attributes)
            || !self.orders.sort(attributes, &mut self.shown)
            || self.orders.has_wanted
        {
            self.shown = attrs(attributes);
            self.shown.retain(|key, _| key != STACK);
            self.stored = Some(stored_attrs(attributes));
        }
    }

    fn shown(&self) -> &Map<'a> {
        &self.shown
    }

    fn stored(&self) -> &Map<'a> {
        self.stored.as_ref().unwrap_or(&self.shown)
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
    ingested: i64,
    ai_calls: Vec<Value>,
    payloads: Vec<Payload>,
    rejected: i64,
    refused: i64,
}

impl Export<'_> {
    fn stacks<'a>(&'a self, resource: &'a [KeyValue<'a>], scope: &'a str) -> Stacks<'a> {
        Stacks {
            resolved: &self.resolved,
            symbols_enabled: self.symbols_enabled,
            project: self.project,
            scope,
            resource,
        }
    }

    fn look_up_stacks(&self, batch: &TracesRequest) {
        if !self.events.allowed() {
            return;
        }
        for resource in &batch.resource_spans {
            let about = resource.resource.as_ref();
            let raw = about.map(|about| &*about.attributes).unwrap_or_default();
            for group in &resource.scope_spans {
                let scope = group.scope.as_ref().map_or("", |scope| scope.name);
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
        batch: &TracesRequest,
        days: &Days,
        insert: usize,
    ) -> Result<()> {
        let rows = Inserts::new(target);
        let mut texts = Texts::default();
        for resource in &batch.resource_spans {
            let origin = Origin::of(resource)?;
            let server = Server {
                project: self.project,
                version: origin.version,
                name: origin.service,
            };
            let server = server.into();
            for group in &resource.scope_spans {
                let scope = Scope::of(group)?;
                let tracer = Tracer {
                    project: self.project,
                    service: origin.service,
                    resource_schema_url: resource.schema_url,
                    resource: &origin.json,
                    scope_schema_url: group.schema_url,
                    scope_name: scope.name,
                    scope_version: scope.version,
                    scope: &scope.json,
                };
                let source = Tracing {
                    origin: &origin,
                    server: &server,
                    scope: &scope,
                    tracer: &tracer.into(),
                };
                for span in &group.spans {
                    if !valid_ids(span) {
                        self.rejected += i64::from(insert == 0);
                    } else if days.insert_of(span) == insert && !self.removed.contains(&key(span)) {
                        if insert < INSERTS {
                            texts.of(&span.attributes);
                            self.store(&rows, &source, span, &texts)?;
                        } else {
                            self.refused += 1;
                        }
                    }
                }
            }
        }
        Ok(rows.finish()?)
    }

    fn store(
        &mut self,
        rows: &Inserts,
        source: &Tracing,
        span: &Span,
        texts: &Texts,
    ) -> Result<()> {
        let Tracing { origin, scope, .. } = source;
        let (start, end) = (span.start_time_unix_nano, span.end_time_unix_nano);
        let at = storable_time(start).unwrap_or_else(|| {
            self.app.health.span_fallback.fetch_add(1, Relaxed);
            self.ingested
        });
        let duration = i64::try_from(end.saturating_sub(start)).unwrap_or(i64::MAX);
        let status = span.status.as_ref();
        let (status_code, status_message) = status.map_or((0, ""), |it| (it.code, it.message));
        if self.kept {
            if span.attributes.iter().any(|field| field.key == CAPTURE_IDS) {
                self.captures
                    .observe(attrs(&span.attributes).get(CAPTURE_IDS));
            }
            spans::insert(
                rows,
                self.project,
                source.tracer,
                NewSpan {
                    trace: span.trace_id,
                    id: span.span_id,
                    parent: otel_id(span.parent_span_id, 8),
                    name: span.name,
                    kind: span.kind,
                    status_code,
                    status_message,
                    start,
                    end,
                    duration,
                    recorded_at: at,
                    trace_state: span.trace_state,
                    flags: span.flags,
                    dropped_attributes: span.dropped_attributes_count,
                    dropped_events: span.dropped_events_count,
                    dropped_links: span.dropped_links_count,
                    attributes: texts.stored(),
                    events: &events(&span.events)?,
                    links: &links(&span.links)?,
                    otlp: &Otlp {
                        resource: origin.otlp,
                        scope: scope.otlp,
                        span: span.raw,
                    },
                },
            )?;
        }

        let kind = if self.client || origin.from_browser {
            None
        } else {
            promoted(span, &origin.index)
        };
        let has_exception = carries_exception(span);
        if kind.is_none() && !has_exception {
            return Ok(());
        }
        let mut name = [0; 24];
        name[..16].copy_from_slice(span.trace_id);
        name[16..].copy_from_slice(span.span_id);
        let id = Uuid::new_v5(&self.namespace, &name);
        let attributes = texts.shown();
        let client_ip = match string_attr(&span.attributes, "client.address") {
            "" => string_attr(&span.attributes, "net.peer.ip"),
            address => address,
        };
        match kind {
            Some(Promoted::Endpoint) if self.kept => {
                let endpoint = Endpoint::of(span);
                let status = endpoint.status;
                let size = int_attr(&span.attributes, "http.response.body.size")
                    .or_else(|| int_attr(&span.attributes, "http.response_content_length"))
                    .unwrap_or_default() as i32;
                self.upload.endpoint();
                endpoints::insert(
                    rows,
                    source.server,
                    NewRequest {
                        id: Field::Id(id),
                        trace: Field::Hex(span.trace_id),
                        span: Field::Hex(span.span_id),
                        parent: Some(Field::Hex(otel_id(span.parent_span_id, 8))),
                        endpoint: &endpoint.name(),
                        duration,
                        recorded_at: Field::Time(at),
                        status,
                        body_size: size,
                        client_ip,
                        attributes: Field::Map(attributes),
                        is_stream: is_streaming(&span.attributes, status),
                    },
                )?;
            }
            Some(Promoted::Task) if self.kept => {
                self.upload.task();
                tasks::insert(
                    rows,
                    source.server,
                    NewRun {
                        id: Field::Id(id),
                        trace: Field::Hex(span.trace_id),
                        span: Field::Hex(span.span_id),
                        parent: Some(Field::Hex(otel_id(span.parent_span_id, 8))),
                        task: span.name,
                        duration,
                        recorded_at: Field::Time(at),
                        client_ip,
                        attributes: Field::Map(attributes),
                    },
                )?;
            }
            Some(Promoted::AiTrace) => {
                if let Some(matcher) = &self.matcher {
                    let call = CallData {
                        project: self.project,
                        uuid: &id.to_string(),
                        trace: &hex::encode(span.trace_id),
                        span: &hex::encode(span.span_id),
                        parent: &hex::encode(otel_id(span.parent_span_id, 8)),
                        at: &stamp(DateTime::from_timestamp_nanos(at)),
                        duration,
                        status: status_code,
                        resource: origin.raw,
                        service: origin.service,
                        version: origin.version,
                        matcher,
                    };
                    let fields = attributes.to_fields();
                    let call = call.store(rows, span, &fields, &mut self.payloads)?;
                    self.ai_calls.push(call);
                }
            }
            _ => {}
        }
        if !has_exception {
            return Ok(());
        }
        Source {
            stacks: self.stacks(origin.raw, scope.name),
            client: self.client,
            events: &self.events,
            project: self.project,
            trace: &hex::encode(span.trace_id),
            span: &hex::encode(span.span_id),
            resource: origin.fields(),
            resource_raw: origin.raw,
            version: origin.version,
        }
        .span_events(
            rows,
            span,
            kind.map(Promoted::trace_type).unwrap_or_default(),
            &attributes.to_fields(),
        )
    }
}
