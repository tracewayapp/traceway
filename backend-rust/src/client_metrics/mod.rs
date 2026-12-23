use super::*;
use metrics::histogram::{self, Histogram};
use opentelemetry_proto::tonic::{
    collector::metrics::v1::ExportMetricsServiceRequest,
    metrics::v1::{
        Exemplar, exemplar::Value as Observed, metric::Data, number_data_point::Value as Number,
    },
};
use std::collections::{BTreeMap, HashSet};
use std::hash::BuildHasher;
use std::sync::{LazyLock, RwLock};
mod dims;
use dims::Guard;
pub(crate) use dims::{catalog, distribution, good};
type Fields = BTreeMap<String, String>;
#[derive(Clone, Hash, Eq, PartialEq)]
struct Key {
    project: String,
    name: String,
    minute: i64,
    dims: Fields,
}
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
const EXAMPLES: u8 = 3;
struct Source<'a> {
    project: &'a str,
    ip: IpAddr,
    country: &'a str,
    now: i64,
    resource: &'a Fields,
}
impl Source<'_> {
    fn get(&self, key: &str) -> &str {
        self.resource.get(key).map_or("", String::as_str)
    }
}
#[derive(Default)]
pub struct Pipeline {
    cells: HashMap<Key, Cell>,
    examples: Vec<Example>,
    /// How many examples each series has in an hour, named by its first minute.
    kept: HashMap<Key, u8>,
    guards: HashMap<String, Guard>,
    batches: Seen,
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
    unsaved: Vec<(String, dims::Entry)>,
    synced: Option<DateTime<Utc>>,
    counted: Option<DateTime<Utc>>,
}
/// The payloads of the last 24 to 48 hours: a Bloom filter in two generations of a day each, so its
/// memory is fixed. Only a resend is checked against it, so a false positive never drops a first upload.
#[derive(Default)]
struct Seen {
    current: Vec<u64>,
    old: Vec<u64>,
    rotated: i64,
}
impl Seen {
    fn insert(&mut self, project: &str, id: &str, now: i64) -> bool {
        if now - self.rotated >= DAY {
            let words = setting("CLIENT_METRICS_DEDUP_MB", 16) << 16;
            self.old = std::mem::replace(&mut self.current, vec![0; words]);
            self.rotated = now;
        }
        let hash = |seed: u8| {
            let hasher = std::hash::BuildHasherDefault::<std::hash::DefaultHasher>::default();
            hasher.hash_one((seed, project, id))
        };
        let (a, b, bits) = (hash(0), hash(1) | 1, self.current.len() as u64 * 64);
        let places = [0, 1, 2, 3].map(|i: u64| a.wrapping_add(i.wrapping_mul(b)) % bits);
        let has = |words: &[u64], p: u64| {
            let word = words.get(p as usize / 64);
            word.is_some_and(|w| w >> (p % 64) & 1 == 1)
        };
        let seen = [&self.current, &self.old].map(|words| places.iter().all(|p| has(words, *p)));
        for p in places {
            self.current[p as usize / 64] |= 1 << (p % 64)
        }
        seen[0] || seen[1]
    }
}
const DAY: i64 = 86_400_000;
fn setting(name: &str, default: usize) -> usize {
    env::var(name)
        .ok()
        .and_then(|v| v.parse().ok())
        .filter(|v| *v > 0)
        .unwrap_or(default)
}
enum Measurement {
    Count(f64),
    Distribution(Histogram, Vec<Exemplar>),
    Event(f64),
}
fn bucket(x: f64) -> i32 {
    (x.log2() * 8.).ceil() as i32 - 1
}
impl Pipeline {
    pub fn health(&self) -> Value {
        let mut dropped: std::collections::BTreeMap<_, _> =
            self.dropped.iter().map(|(k, v)| (*k, *v)).collect();
        for reason in [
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
        ] {
            dropped.entry(reason).or_default();
        }
        json!({"requests":self.requests,"observations":self.observed,"cells":self.cells.len(),
        "maxCells":setting("CLIENT_METRICS_MAX_CELLS",500000),"foldedDimensions":self.folded,"flushes":self.flushes,
        "lastFlushMs":self.flush_ms,"lastFlushRows":self.flush_rows,"duplicatePayloads":self.duplicates,"dropped":dropped,"droppedTotal":self.dropped.values().sum::<usize>()})
    }
    fn drop_n(&mut self, reason: &'static str, n: usize) {
        *self.dropped.entry(reason).or_default() += n;
    }
    fn add(
        &mut self,
        src: &Source<'_>,
        name: &str,
        ts: u64,
        attributes: Fields,
        data: Measurement,
    ) {
        let now = src.now;
        let event = matches!(data, Measurement::Event(_));
        let offset = if event {
            0
        } else {
            src.get("traceway.sent_at")
                .parse::<f64>()
                .ok()
                .filter(|x| *x > 0.)
                .map_or(0, |x| now - x as i64)
        };
        let at = if ts == 0 {
            now
        } else {
            (ts / 1_000_000) as i64 + offset
        };
        if !(now - 72 * 3600000..=now + 300000).contains(&at) {
            return self.drop_n("late", 1);
        }
        let weight = if event {
            1.
        } else {
            src.get("traceway.sample_rate")
                .parse::<f64>()
                .ok()
                .filter(|x| *x > 0. && *x < 1.)
                .map_or(1., |x| (1. / x).min(1000.))
        };
        let spec = catalog(name);
        let counter = matches!(data, Measurement::Count(_));
        if spec.is_some_and(|(_, max)| counter != (max == 0.)) {
            return self.drop_n("unsupported", 1);
        }
        if spec.is_none() && event {
            return self.drop_n("unknown_metric", 1);
        }
        let limit = spec.map_or(1e12, |(_, max)| max);
        let mut cost = match &data {
            Measurement::Distribution(h, _) => h.count,
            Measurement::Event(_) => 1.,
            Measurement::Count(v) if spec.is_none() => {
                if *v > 0. {
                    1.
                } else {
                    0.
                }
            }
            Measurement::Count(v) if name.starts_with("app.frames.") => *v / 60.,
            Measurement::Count(v) => *v,
        };
        let user = name.starts_with("browser.user") || name.starts_with("app.user");
        if user {
            cost = cost.min(1.)
        }
        if cost <= 0. || !cost.is_finite() {
            return;
        }
        if self.minute != now / 60000 {
            self.minute = now / 60000;
            self.limits.clear();
        }
        let used = self.limits.entry((src.project.into(), src.ip)).or_default();
        // A balancer spreads one address over every replica.
        if *used + cost > 6000. / slo::instances() as f64 {
            return self.drop_n("rate_limit", 1);
        }
        *used += cost;
        let guard = self.guards.entry(src.project.into()).or_default();
        let Some(dims) = guard.resolve(name, src.resource, &attributes, src.country, now / DAY)
        else {
            return self.drop_n(
                if spec.is_some() {
                    "cardinality"
                } else {
                    "unknown_metric"
                },
                1,
            );
        };
        self.folded += dims.values().filter(|v| *v == "other").count() as u64;
        let key = Key {
            project: src.project.into(),
            name: name.into(),
            minute: at / 60000,
            dims,
        };
        if self.cells.len() >= setting("CLIENT_METRICS_MAX_CELLS", 500000)
            && !self.cells.contains_key(&key)
        {
            return self.drop_n("memory", 1);
        }
        let hour = Key {
            minute: at.div_euclid(3_600_000) * 60,
            ..key.clone()
        };
        let cell = self.cells.entry(key).or_default();
        self.observed += 1;
        match data {
            Measurement::Count(v) => cell.count += v.min(if user { 1. } else { 2e6 }) * weight,
            Measurement::Event(v) => {
                let x = v.min(limit);
                let mut h = Histogram {
                    min: x,
                    max: x,
                    count: 1.,
                    squares: 1.,
                    total: x,
                    ..Default::default()
                };
                if x < 1e-6 {
                    h.zero = 1.
                } else {
                    h.buckets.insert(bucket(x), 1.);
                }
                cell.histogram.merge(h);
            }
            Measurement::Distribution(mut h, examples) => {
                h.scale(weight);
                h.total = h.total.min(h.count * limit);
                h.min = h.min.min(limit);
                h.max = h.max.min(limit);
                let top = bucket(limit);
                let moved = h.buckets.split_off(&(top + 1)).into_values().sum::<f64>();
                if moved > 0. {
                    *h.buckets.entry(top).or_default() += moved
                }
                cell.histogram.merge(h);
                for e in examples {
                    let fields = ingest::attrs(&e.filtered_attributes);
                    let Some(session) = fields
                        .get("session.id")
                        .filter(|s| Uuid::parse_str(s).is_ok())
                    else {
                        continue;
                    };
                    let value = match e.value {
                        Some(Observed::AsDouble(x)) => x,
                        Some(Observed::AsInt(x)) => x as f64,
                        _ => continue,
                    }
                    .min(limit);
                    let kept = self.kept.entry(hour.clone()).or_default();
                    if *kept == EXAMPLES {
                        break;
                    }
                    *kept += 1;
                    let target = fields.get("traceway.target").map_or("", String::as_str);
                    self.examples.push(Example {
                        project: hour.project.clone(),
                        name: hour.name.clone(),
                        dims: hour.dims.clone(),
                        nanos: if ts == 0 {
                            now * 1_000_000
                        } else {
                            ts as i64 + offset * 1_000_000
                        },
                        value,
                        session: session.clone(),
                        target: target[..target.floor_char_boundary(100)].into(),
                    });
                }
            }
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
        let now = Utc::now().timestamp_millis();
        let mut points = 0;
        for resource in batch.resource_metrics {
            let fields = ingest::attrs(&resource.resource.unwrap_or_default().attributes);
            let src = Source {
                project,
                resource: &fields,
                now,
                ip,
                country,
            };
            let id = src.get("traceway.batch_id");
            if (1..=64).contains(&id.len()) {
                let seen = self.batches.insert(project, id, now);
                if seen && src.get("traceway.retry") == "true" {
                    self.duplicates += 1;
                    self.drop_n("duplicate", 1);
                    continue;
                }
            }
            for m in resource.scope_metrics.into_iter().flat_map(|g| g.metrics) {
                let mut add = |ts, attrs, data| {
                    points += 1;
                    if points > 2000 {
                        self.drop_n("request_limit", 1)
                    } else {
                        self.add(&src, &m.name, ts, attrs, data)
                    }
                };
                match m.data {
                    Some(Data::Histogram(h)) if h.aggregation_temporality == 1 => {
                        for p in h.data_points {
                            add(
                                p.time_unix_nano,
                                ingest::attrs(&p.attributes),
                                Measurement::Distribution(Histogram::explicit(&p), p.exemplars),
                            );
                        }
                    }
                    Some(Data::ExponentialHistogram(h)) if h.aggregation_temporality == 1 => {
                        for p in h.data_points {
                            add(
                                p.time_unix_nano,
                                ingest::attrs(&p.attributes),
                                Measurement::Distribution(Histogram::exponential(&p), p.exemplars),
                            );
                        }
                    }
                    Some(Data::Sum(s)) if s.is_monotonic && s.aggregation_temporality == 1 => {
                        for p in s.data_points {
                            let n = match p.value {
                                Some(Number::AsInt(n)) => n as f64,
                                Some(Number::AsDouble(n)) => n,
                                None => continue,
                            };
                            add(
                                p.time_unix_nano,
                                ingest::attrs(&p.attributes),
                                Measurement::Count(n),
                            );
                        }
                    }
                    Some(Data::Gauge(g)) => self.drop_n("unsupported", g.data_points.len()),
                    Some(Data::ExponentialHistogram(h)) => {
                        self.drop_n("temporality", h.data_points.len())
                    }
                    Some(Data::Histogram(h)) => self.drop_n("temporality", h.data_points.len()),
                    Some(Data::Sum(s)) => self.drop_n("temporality", s.data_points.len()),
                    _ => {}
                }
            }
        }
    }
}

/// The path of a page URL as url.Parse(raw).EscapedPath() reads it: its query and fragment would make
/// every visit its own series.
fn url_path(raw: &str) -> String {
    use http1::url::{PATH, parse, unescape};
    let (page, fragment) = raw.split_once('#').unwrap_or((raw, ""));
    let path = parse(page.as_bytes(), false).map(|url| url.escaped_path());
    if unescape(fragment.as_bytes(), PATH).is_none() {
        return String::new();
    }
    path.unwrap_or_default()
}

type Countries = maxminddb::Reader<Vec<u8>>;
/// The country database, read into memory because an operator replaces the file in place.
struct Database {
    path: String,
    reader: RwLock<Option<Arc<Countries>>>,
    read: Mutex<(Option<std::time::SystemTime>, Instant)>,
}
impl Database {
    fn load(
        &self,
        modified: &mut Option<std::time::SystemTime>,
    ) -> std::result::Result<(), String> {
        let text = |e: std::io::Error| format!("GEOIP_DB_PATH: {e}");
        let changed = std::fs::metadata(&self.path).and_then(|m| m.modified());
        let changed = Some(changed.map_err(text)?);
        if *modified != changed {
            let reader = Countries::from_source(std::fs::read(&self.path).map_err(text)?);
            let reader = reader.map_err(|e| {
                format!("GEOIP_DB_PATH {} is not a MaxMind DB file: {e}", self.path)
            })?;
            *self.reader.write().unwrap_or_else(|e| e.into_inner()) = Some(Arc::new(reader));
            *modified = changed;
        }
        Ok(())
    }
    fn country(&self, ip: IpAddr) -> Option<String> {
        // One request an hour looks whether the file was replaced; the others keep their reader.
        if let Ok(mut read) = self.read.try_lock()
            && read.0.is_some()
            && read.1.elapsed() >= Duration::from_secs(3600)
        {
            read.1 = Instant::now();
            if let Err(e) = self.load(&mut read.0) {
                monitoring::capture_error("geoip: reloading the country database", &e)
            }
        }
        let reader = self
            .reader
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone()?;
        let path = maxminddb::path!["country", "iso_code"];
        let found = reader.lookup(ip.to_canonical()).ok()?;
        found.decode_path::<String>(&path).ok()?
    }
}
static COUNTRIES: LazyLock<Database> = LazyLock::new(|| {
    let database = Database {
        path: env::var("GEOIP_DB_PATH").unwrap_or_default().trim().into(),
        reader: RwLock::default(),
        read: Mutex::new((None, Instant::now())),
    };
    if !database.path.is_empty()
        && let Err(e) = database.load(&mut database.read.guard().0)
    {
        monitoring::capture_error("country lookup is off", &e)
    }
    database
});

/// The country a trusted proxy names in GEOIP_COUNTRY_HEADER, else the one GEOIP_DB_PATH has for the address.
pub fn country<'a>(header: impl Fn(&str) -> &'a str, ip: IpAddr) -> String {
    static NAME: LazyLock<String> = LazyLock::new(|| {
        env::var("GEOIP_COUNTRY_HEADER")
            .unwrap_or_default()
            .trim()
            .to_owned()
    });
    let known = |code: &str| {
        let code = code.trim().to_ascii_uppercase();
        let letters = code.len() == 2 && code.bytes().all(|b| b.is_ascii_uppercase());
        (letters && code != "XX").then_some(code)
    };
    let named = if NAME.is_empty() {
        None
    } else {
        known(header(&NAME))
    };
    named
        .or_else(|| known(&COUNTRIES.country(ip)?))
        .unwrap_or_default()
}

/// One number a browser SDK event carries.
pub struct Vital {
    name: String,
    value: f64,
    ts: u64,
    fields: Fields,
}
pub fn vitals(event: &str, ts: u64, res: &Fields, attrs: &Fields) -> Vec<Vital> {
    let aggregated = res.get("traceway.metrics").map(String::as_str) == Some("aggregated");
    let measure = |name: &str, attr: &str, keys: &[&str]| -> Option<Vital> {
        let value = attrs.get(&format!("{event}.{attr}"))?.parse::<f64>().ok()?;
        let mut fields = Fields::new();
        for key in keys {
            if let Some(val) = attrs.get(&format!("{event}.{key}")) {
                fields.insert(key.to_string(), val.clone());
            }
        }
        if let Some(path) = attrs.get("url.full").map(|u| url_path(u)) {
            fields.insert("url.path".into(), path);
        }
        fields.retain(|_, v| !v.is_empty());
        (value.is_finite() && value >= 0.).then(|| Vital {
            name: name.into(),
            value,
            ts,
            fields,
        })
    };
    let found = match event {
        _ if aggregated => vec![],
        "browser.web_vital" => attrs.get("browser.web_vital.name").map_or(vec![], |v| {
            let name = format!("browser.web_vital.{}", v.to_lowercase());
            vec![measure(&name, "value", &["rating", "navigation_type"])]
        }),
        "browser.long_task" => vec![measure("browser.long_task.duration", "duration", &["type"])],
        "browser.route_timing" => vec![measure(
            "browser.route_timing.duration",
            "duration",
            &["outcome", "type"],
        )],
        "browser.navigation_timing" => vec![
            measure("browser.page_load.duration", "load_event_end", &[]),
            measure(
                "browser.page_load.dom_content_loaded",
                "dom_content_loaded_event_end",
                &[],
            ),
        ],
        _ => vec![],
    };
    found.into_iter().flatten().collect()
}
/// Records the vitals of an upload whose log records are stored, by resource.
pub fn observe(
    app: &App,
    project: &str,
    ip: IpAddr,
    country: &str,
    vitals: Vec<(Fields, Vec<Vital>)>,
) {
    if vitals.is_empty() {
        return;
    }
    let mut pipeline = app.client_metrics.guard();
    for (resource, found) in vitals {
        let src = Source {
            project,
            resource: &resource,
            now: Utc::now().timestamp_millis(),
            ip,
            country,
        };
        for v in found {
            pipeline.add(&src, &v.name, v.ts, v.fields, Measurement::Event(v.value))
        }
    }
}

fn store(app: &App, cells: HashMap<Key, Cell>, examples: Vec<Example>) -> Result<()> {
    let mut names = BTreeMap::new();
    let mut db = app.store()?;
    let tx = db.transaction()?;
    let mut points = telemetry::Inserter::new(
        &tx,
        "metric_points",
        "project_id,name,value,tags,recorded_at",
    );
    let mut distributions = vec![];
    for (key, cell) in cells {
        let distribution = cell.histogram.count > 0.;
        let kind = if distribution { "histogram" } else { "counter" };
        names
            .entry((key.project.clone(), key.name.clone()))
            .or_insert_with(|| {
                let unit =
                    catalog(&key.name).map_or(if distribution { "" } else { "count" }, |m| m.0);
                (kind, unit)
            });
        if cell.count > 0. {
            let at = stamp(DateTime::from_timestamp(key.minute * 60, 0).ok_or_else(invalid)?);
            points.add(telemetry::params![
                key.project,
                key.name,
                cell.count,
                json!(key.dims),
                at
            ])?;
        }
        if distribution {
            distributions.push((key, cell.histogram))
        }
    }
    points.finish()?;
    let mut rows = histogram::Writer::new(&tx);
    for (key, h) in distributions {
        let time = key.minute as u64 * 60_000_000_000;
        rows.add(&key.project, &key.name, &key.dims, time, h)?;
    }
    rows.finish()?;
    let mut rows = telemetry::Inserter::new(
        &tx,
        "metric_exemplars",
        "project_id,name,recorded_at,dims,value,session_id,target",
    );
    for e in examples {
        // ClickHouse keeps the second alone.
        let grain = if cfg!(feature = "pgch") {
            1_000_000_000
        } else {
            1
        };
        let at = DateTime::from_timestamp_nanos(e.nanos / grain * grain);
        rows.add(telemetry::params![
            e.project,
            e.name,
            stamp(at),
            json!(e.dims),
            e.value,
            e.session,
            e.target
        ])?;
    }
    rows.finish()?;
    tx.commit()?;
    drop(db);
    // The cells are stored: a registry that cannot be written now is written by a later flush.
    if let Err(e) = register(app, names) {
        monitoring::capture_error("failed to auto-register OTLP metrics", &e.1)
    }
    Ok(())
}

fn register(app: &App, names: BTreeMap<(String, String), (&str, &str)>) -> Result<()> {
    let known = |project: &str, name: &str, kind: &str| (project.into(), format!("{name}\0{kind}"));
    let missing: Vec<_> = {
        let registered = app.registered.names.guard();
        names
            .into_iter()
            .filter(|((project, name), (kind, _))| {
                !registered.contains(&known(project, name, kind))
            })
            .collect()
    };
    if missing.is_empty() {
        return Ok(());
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    for ((project, name), (kind, unit)) in &missing {
        tx.execute("INSERT INTO metric_registry(project_id,name,metric_type,unit,created_at) VALUES(?,?,?,?,?) ON CONFLICT(project_id,name) DO UPDATE SET metric_type=excluded.metric_type WHERE metric_registry.metric_type='gauge' AND excluded.metric_type='histogram'",params![project,name,kind,unit,now()])?;
    }
    tx.commit()?;
    drop(db);
    app.registered.names.guard().extend(
        missing
            .iter()
            .map(|((project, name), (kind, _))| known(project, name, kind)),
    );
    Ok(())
}

pub fn flush(app: &App) -> Result<()> {
    let _flushing = app.client_flush.guard();
    let start = Instant::now();
    let (cells, examples) = {
        let state = &mut *app.client_metrics.guard();
        let hour = Utc::now().timestamp().div_euclid(3600);
        state.kept.retain(|k, _| k.minute >= (hour - 1) * 60);
        (
            std::mem::take(&mut state.cells),
            std::mem::take(&mut state.examples),
        )
    };
    if cells.is_empty() {
        return Ok(());
    }
    let n = cells.len();
    let result = store(app, cells, examples);
    let mut state = app.client_metrics.guard();
    state.flushes += 1;
    state.flush_ms = start.elapsed().as_millis();
    state.flush_rows = n;
    if result.is_err() {
        state.drop_n("flush_failed", n)
    }
    result
}

/// Saves what the guards admitted and reads what the other replicas did, so a cap is one number for
/// the deployment and a restart does not start it again.
fn sync(app: &App) -> Result<()> {
    let _flushing = app.client_flush.guard();
    let now = Utc::now();
    let day = now.timestamp_millis() / DAY;
    let (unsaved, synced, counted) = {
        let state = &mut *app.client_metrics.guard();
        for (project, guard) in &mut state.guards {
            let admitted = guard.take_pending().into_iter();
            state.unsaved.extend(admitted.map(|e| (project.clone(), e)))
        }
        (
            std::mem::take(&mut state.unsaved),
            state.synced,
            state.counted,
        )
    };
    let today = synced.is_some_and(|at| at.timestamp_millis() / DAY == day);
    let since = synced.filter(|_| today).unwrap_or_default();
    let share = || -> Result<Vec<(String, String, String)>> {
        let mut db = app.db()?;
        let tx = db.transaction()?;
        for (project, (day, scope, value)) in &unsaved {
            tx.execute("INSERT INTO client_metric_guard_entries(project_id,day,scope,value,created_at) VALUES(?,?,?,?,?) ON CONFLICT(project_id,day,scope,value) DO NOTHING", params![project, day, scope, value, stamp(now)])?;
        }
        if synced.is_some() && !today {
            tx.execute(
                "DELETE FROM client_metric_guard_entries WHERE day>0 AND day<?",
                [day - 1],
            )?;
        }
        let entries = tx
            .prepare("SELECT project_id,scope,value FROM client_metric_guard_entries WHERE day IN (0,?) AND created_at>?")?
            .query_map(params![day, stamp(since - chrono::Duration::minutes(2))], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?))
            })?
            .collect::<rusqlite::Result<_>>()?;
        tx.commit()?;
        Ok(entries)
    };
    match share() {
        Ok(entries) => {
            let mut state = app.client_metrics.guard();
            state.synced = Some(now);
            for (project, scope, value) in entries {
                state
                    .guards
                    .entry(project)
                    .or_default()
                    .merge(day, &scope, value)
            }
        }
        Err(e) => {
            let mut unsaved = unsaved;
            let excess = unsaved.len().saturating_sub(20_000);
            unsaved.drain(..excess);
            app.client_metrics.guard().unsaved.splice(0..0, unsaved);
            return Err(e);
        }
    }
    if counted.is_none_or(|at| (now - at).num_seconds() >= 60) {
        app.client_metrics.guard().counted = Some(now);
        let midnight = DateTime::from_timestamp_millis(day * DAY).ok_or_else(invalid)?;
        let budget = dims::SERIES_BUDGET;
        let stored = metrics::histogram::busy(&*app.view(None)?, midnight, budget / 2, budget * 2)?;
        let mut state = app.client_metrics.guard();
        for (project, name, series) in stored {
            state
                .guards
                .entry(project)
                .or_default()
                .count(day, name, &series)
        }
    }
    Ok(())
}
pub fn start(app: &Arc<App>) {
    LazyLock::force(&COUNTRIES);
    let sync = |app: &App| {
        if let Some(Err(e)) = crate::unwind::tick(|| sync(app)) {
            monitoring::capture_error("client metrics caps could not be shared", &e.1)
        }
    };
    sync(app);
    let weak = Arc::downgrade(app);
    let period = Duration::from_secs(setting("CLIENT_METRICS_FLUSH_SECONDS", 10) as u64);
    std::thread::spawn(move || {
        loop {
            std::thread::sleep(period);
            let Some(app) = weak.upgrade() else { break };
            if let Some(Err(e)) = crate::unwind::tick(|| flush(&app)) {
                monitoring::capture_error("client metrics flush failed", &e.1)
            }
            sync(&app)
        }
    });
}

#[cfg(test)]
mod tests {
    #[test]
    fn page_paths_like_go() {
        for (raw, want) in [
            ("https://x.io/items/1?secret=x#cart", "/items/1"),
            ("https://x.io", ""),
            ("/checkout?step=2", "/checkout"),
            ("https://x.io/a%20b", "/a%20b"),
            ("mailto:me@x.io", ""),
            ("https://x.io/café/a b", "/caf%C3%A9/a%20b"),
            ("https://x.io/a%2Fb", "/a%2Fb"),
            ("https://x.io/a%2Fé", "/a/%C3%A9"),
            ("https://x.io/[id]", "/[id]"),
            ("https://x.io/50%", ""),
            ("https://x.io/a#%zz", ""),
            ("//x.io/a", "/a"),
            ("a/b?c", "a/b"),
        ] {
            assert_eq!(super::url_path(raw), want, "{raw}");
        }
    }

    #[test]
    fn a_resend_is_known_for_a_day_and_forgotten_after_two() {
        let mut seen = super::Seen::default();
        let at = |hours: i64| 1_800_000_000_000 + hours * 3_600_000;
        assert!(!seen.insert("p", "one", at(0)));
        assert!(seen.insert("p", "one", at(1)));
        assert!(!seen.insert("q", "one", at(1)));
        assert!(seen.insert("p", "one", at(25)));
        assert!(!seen.insert("p", "two", at(26)));
        assert!(!seen.insert("p", "three", at(50)));
        assert!(!seen.insert("p", "one", at(75)));
        let fresh = (0..100_000).filter(|i| seen.insert("p", &i.to_string(), at(76)));
        assert_eq!(fresh.count(), 0);
    }
}
