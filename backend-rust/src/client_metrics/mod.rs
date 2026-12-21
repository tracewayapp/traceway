use super::*;
use metrics::histogram::{Histogram, Sample};
use opentelemetry_proto::tonic::{
    collector::metrics::v1::ExportMetricsServiceRequest,
    metrics::v1::{
        Exemplar, exemplar::Value as Example, metric::Data, number_data_point::Value as Number,
    },
};
use std::collections::{BTreeMap, HashSet};
use std::sync::LazyLock;
mod dims;
use dims::Guard;
pub(crate) use dims::catalog;
type Fields = BTreeMap<String, String>;
#[derive(Hash, Eq, PartialEq)]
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
    weight_squares: f64,
    example: Option<(f64, String, String)>,
}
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
    guards: HashMap<String, Guard>,
    batches: HashMap<(String, String), i64>,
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
}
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
        if *used + cost > 6000. {
            return self.drop_n("rate_limit", 1);
        }
        *used += cost;
        let guard = self.guards.entry(src.project.into()).or_default();
        let Some(dims) =
            guard.resolve(name, src.resource, &attributes, src.country, now / 86400000)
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
                    total: x,
                    ..Default::default()
                };
                if x < 1e-6 {
                    h.zero = 1.
                } else {
                    h.buckets.insert(bucket(x), 1.);
                }
                cell.histogram.merge(h);
                cell.weight_squares += 1.;
            }
            Measurement::Distribution(mut h, examples) => {
                cell.weight_squares += h.count * weight * weight;
                h.count *= weight;
                h.total = (h.total * weight).min(h.count * limit);
                h.zero *= weight;
                h.min = h.min.min(limit);
                h.max = h.max.min(limit);
                for n in h.buckets.values_mut() {
                    *n *= weight
                }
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
                        Some(Example::AsDouble(x)) => x,
                        Some(Example::AsInt(x)) => x as f64,
                        _ => continue,
                    }
                    .min(limit);
                    if cell.example.as_ref().is_none_or(|ex| ex.0 < value) {
                        let target = fields.get("traceway.target").map_or("", String::as_str);
                        cell.example = Some((
                            value,
                            session.clone(),
                            target[..target.floor_char_boundary(100)].into(),
                        ));
                    }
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
                let capacity = setting("CLIENT_METRICS_DEDUP_MB", 16).saturating_mul(8192);
                if self.batches.len() >= capacity {
                    self.batches.retain(|_, t| *t > now - 86400000)
                }
                let key = (project.into(), id.to_owned());
                let seen = self.batches.get(&key).is_some_and(|t| *t > now - 86400000);
                if self.batches.len() < capacity {
                    self.batches.insert(key, now);
                }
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

/// The escaped path of a page URL, without its query and fragment, as url.Parse(raw).EscapedPath() reads it.
fn url_path(raw: &str) -> &str {
    let raw = &raw[..raw.find(['?', '#']).unwrap_or(raw.len())];
    let scheme = raw.find(':').filter(|&i| {
        i > 0
            && raw.as_bytes()[0].is_ascii_alphabetic()
            && raw[..i]
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'-' | b'.'))
    });
    let rest = match scheme {
        Some(i) => &raw[i + 1..],
        None => raw,
    };
    match rest.strip_prefix("//") {
        Some(authority) => authority.find('/').map_or("", |i| &authority[i..]),
        None if scheme.is_some() && !rest.starts_with('/') => "",
        None => rest,
    }
}

/// The country a trusted proxy names in GEOIP_COUNTRY_HEADER. A MaxMind database (GEOIP_DB_PATH) is not read.
pub fn country<'a>(header: impl Fn(&str) -> &'a str) -> String {
    static NAME: LazyLock<String> = LazyLock::new(|| {
        env::var("GEOIP_COUNTRY_HEADER")
            .unwrap_or_default()
            .trim()
            .to_owned()
    });
    if NAME.is_empty() {
        return String::new();
    }
    let code = header(NAME.as_str()).trim().to_ascii_uppercase();
    if code.len() == 2 && code.bytes().all(|b| b.is_ascii_uppercase()) && code != "XX" {
        code
    } else {
        String::new()
    }
}

#[allow(clippy::too_many_arguments)]
pub fn observe(
    app: &App,
    project: &str,
    ip: IpAddr,
    country: &str,
    event: &str,
    ts: u64,
    res: &Fields,
    attrs: &Fields,
) -> Result<()> {
    if res
        .get("traceway.metrics")
        .is_some_and(|s| s == "aggregated")
    {
        return Ok(());
    }
    let src = Source {
        project,
        resource: res,
        now: Utc::now().timestamp_millis(),
        ip,
        country,
    };
    let add = |name: &str, attr: &str, keys: &[&str]| -> Result<()> {
        let Some(v) = attrs
            .get(&format!("{event}.{attr}"))
            .and_then(|v| v.parse::<f64>().ok())
            .filter(|v| v.is_finite() && *v >= 0.)
        else {
            return Ok(());
        };
        let mut fields = Fields::new();
        for key in keys {
            if let Some(val) = attrs
                .get(&format!("{event}.{key}"))
                .filter(|v| !v.is_empty())
            {
                fields.insert(key.to_string(), val.clone());
            }
        }
        if let Some(path) = attrs
            .get("url.full")
            .map(|u| url_path(u))
            .filter(|p| !p.is_empty())
        {
            fields.insert("url.path".into(), path.into());
        }
        app.client_metrics
            .guard()
            .add(&src, name, ts, fields, Measurement::Event(v));
        Ok(())
    };
    match event {
        "browser.web_vital" => {
            if let Some(v) = attrs.get("browser.web_vital.name") {
                add(
                    &format!("browser.web_vital.{}", v.to_lowercase()),
                    "value",
                    &["rating", "navigation_type"],
                )?;
            }
        }
        "browser.long_task" => add("browser.long_task.duration", "duration", &["type"])?,
        "browser.route_timing" => add(
            "browser.route_timing.duration",
            "duration",
            &["outcome", "type"],
        )?,
        "browser.navigation_timing" => {
            add("browser.page_load.duration", "load_event_end", &[])?;
            add(
                "browser.page_load.dom_content_loaded",
                "dom_content_loaded_event_end",
                &[],
            )?;
        }
        _ => {}
    }
    Ok(())
}

fn store(app: &App, cells: HashMap<Key, Cell>) -> Result<()> {
    let mut names = BTreeMap::new();
    let mut db = app.store()?;
    let tx = db.transaction()?;
    for (key, cell) in cells {
        let Key {
            project,
            name,
            minute,
            dims,
        } = key;
        let distribution = cell.histogram.count > 0.;
        let kind = if distribution { "histogram" } else { "counter" };
        names
            .entry((project.clone(), name.clone()))
            .or_insert_with(|| {
                let unit = catalog(&name).map_or(if distribution { "" } else { "count" }, |m| m.0);
                (kind, unit)
            });
        let seconds = minute * 60;
        let at = stamp(DateTime::from_timestamp(seconds, 0).ok_or_else(invalid)?);
        if cell.count > 0. {
            tx.execute("INSERT INTO metric_points(project_id,name,value,tags,recorded_at) VALUES(?,?,?,?,?)",telemetry::params![project,name,cell.count,json!(dims),at])?;
        }
        if distribution {
            metrics::histogram::write(
                &tx,
                Sample {
                    project: &project,
                    name: &name,
                    time: seconds as u64 * 1_000_000_000,
                    tags: &dims,
                    cumulative: false,
                },
                cell.histogram,
                cell.weight_squares,
            )?;
        }
        if let Some((value, sid, target)) = cell.example {
            tx.execute("INSERT INTO metric_exemplars(project_id,name,recorded_at,dims,value,session_id,target) VALUES(?,?,?,?,?,?,?)",telemetry::params![project,name,at,json!(dims),value,sid,target])?;
        }
    }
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
        let registered = app.registered.guard();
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
    app.registered.guard().extend(
        missing
            .iter()
            .map(|((project, name), (kind, _))| known(project, name, kind)),
    );
    Ok(())
}

pub fn flush(app: &App) -> Result<()> {
    let _flushing = app.client_flush.guard();
    let start = Instant::now();
    let cells = std::mem::take(&mut app.client_metrics.guard().cells);
    if cells.is_empty() {
        return Ok(());
    }
    let n = cells.len();
    let result = store(app, cells);
    let mut state = app.client_metrics.guard();
    state.flushes += 1;
    state.flush_ms = start.elapsed().as_millis();
    state.flush_rows = n;
    if result.is_err() {
        state.drop_n("flush_failed", n)
    }
    result
}
pub fn start(app: &Arc<App>) {
    let weak = Arc::downgrade(app);
    let period = Duration::from_secs(setting("CLIENT_METRICS_FLUSH_SECONDS", 10) as u64);
    std::thread::spawn(move || {
        loop {
            std::thread::sleep(period);
            let Some(app) = weak.upgrade() else { break };
            if let Some(Err(e)) = crate::unwind::tick(|| flush(&app)) {
                monitoring::capture_error("client metrics flush failed", &e.1)
            }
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
        ] {
            assert_eq!(super::url_path(raw), want, "{raw}");
        }
    }
}
