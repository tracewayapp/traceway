use super::*;
use plan::field as text;
use std::collections::{BTreeMap, BTreeSet};
mod gunzip;
pub use gunzip::{read_all as gunzip, zlib};
mod legacy;
mod otlp;
mod parse;
mod pprof;
mod read;
pub use read::query;
type Labels = BTreeMap<String, String>;
type Stacks = BTreeMap<Vec<String>, i64>;
const MAX_EXPANDED: usize = 64 * 1024 * 1024;
#[derive(Default)]
struct Series {
    unit: String,
    samples: BTreeMap<(u64, Labels), i64>,
}
#[derive(Default)]
struct Batch {
    service: String,
    host: String,
    version: String,
    start: DateTime<Utc>,
    duration: i64,
    stacks: BTreeMap<u64, Vec<String>>,
    series: BTreeMap<String, Series>,
    remaining: usize,
}
fn gauge(kind: &str) -> bool {
    let s = kind.to_ascii_lowercase();
    matches!(s.as_str(), "goroutine" | "goroutines" | "threads")
        || ["inuse", "in_use", "live"].iter().any(|k| s.contains(k))
}
impl Batch {
    fn time(&mut self, start: i64, duration: i64) {
        self.start = if start > 0 {
            DateTime::from_timestamp_nanos(start)
        } else {
            Utc::now()
        };
        self.duration = duration.max(0);
    }
    fn charge(&mut self, s: &str) -> Result<()> {
        self.remaining = self
            .remaining
            .checked_sub(s.len() + 32)
            .ok_or_else(|| err(413, "profile exceeds expanded size limit"))?;
        Ok(())
    }
    fn add(
        &mut self,
        name: &str,
        unit: &str,
        frames: &[String],
        labels: &Labels,
        value: i64,
    ) -> Result<()> {
        if frames.is_empty() || name.is_empty() || value == 0 {
            return Ok(());
        }
        self.charge(name)?;
        self.charge(unit)?;
        for (k, v) in labels {
            self.charge(k)?;
            self.charge(v)?
        }
        let hash = frames
            .iter()
            .flat_map(|x| x.bytes().chain([0]))
            .fold(0xcbf29ce484222325u64, |h, b| {
                (h ^ b as u64).wrapping_mul(0x100000001b3)
            });
        self.stacks.entry(hash).or_insert_with(|| frames.to_owned());
        let series = self.series.entry(name.to_string()).or_default();
        series.unit = unit.into();
        let entry = series.samples.entry((hash, labels.clone())).or_default();
        *entry = entry.wrapping_add(value);
        Ok(())
    }
    fn persist(self, tx: &telemetry::Connection, p: &str, key: &str) -> Result<()> {
        let start = stamp(self.start);
        let end = stamp(self.start + chrono::Duration::nanoseconds(self.duration));
        for (hash, frames) in self.stacks {
            tx.prepare_cached("INSERT OR REPLACE INTO profiling_stacks(project_id,service_name,stack_hash,stack,last_seen) VALUES(?,?,?,?,?)")?.execute(telemetry::params![p,self.service,hash as i64,json!(frames).to_string(),end])?;
        }
        let rows = telemetry::Inserts::new(tx);
        for (name, series) in self.series {
            let id = Uuid::new_v4().to_string();
            let count = series.samples.len() as i64;
            let is_gauge = i64::from(gauge(&name));
            let mut sum = 0i64;
            for ((hash, labels), v) in series.samples {
                sum = sum.wrapping_add(v);
                rows.add("profiling_samples","project_id,profile_id,service_name,type,unit,is_gauge,start_time,end_time,stack_hash,value,labels,server_name,app_version",telemetry::params![p,id,self.service,name,series.unit,is_gauge,start,end,hash as i64,v,json!(labels).to_string(),self.host,self.version])?;
            }
            rows.add("profiles","id,project_id,recorded_at,duration,service_name,profile_type,unit,is_gauge,sample_count,total_value,server_name,app_version,storage_key",telemetry::params![id,p,start,self.duration,self.service,name,series.unit,is_gauge,count,sum,self.host,self.version,key])?;
        }
        rows.finish()?;
        Ok(())
    }
}
/// Whether the original upload of a pprof profile is kept beside its rows.
pub fn archives() -> bool {
    env::var("PROFILE_ARCHIVE_RAW")
        .is_ok_and(|v| moveover::parse_bool(v.trim()).unwrap_or_default())
}
fn project(app: &App, p: &str) -> Result<(String, BTreeSet<String>)> {
    let (name, extra) = app.known.profiles.or_last(p, || {
        Ok(app.lookup()?.query_row(
            "SELECT name,profile_label_allowlist FROM projects WHERE id=?",
            [p],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?)
    })?;
    let mut keys = BTreeSet::from(["endpoint".into()]);
    for key in extra
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
    {
        keys.insert(key.trim().to_owned());
    }
    Ok((name, keys))
}
pub fn ingest(app: &App, c: &ingest::Received, p: &str, data: &[u8]) -> Result<Response> {
    let started = Instant::now();
    let (name, keys) = project(app, p)?;
    let native = c.signal == ingest::Signal::Pprof;
    let batches = if native {
        let service = get(&c.query, "service");
        let batch = Batch {
            service: if service.is_empty() {
                name
            } else {
                service.into()
            },
            host: get(&c.query, "serverName").into(),
            version: get(&c.query, "appVersion").into(),
            remaining: MAX_EXPANDED,
            ..Default::default()
        };
        vec![pprof::decode(data, batch, &keys, app.report_limit)?]
    } else {
        otlp::decode(data, c.protobuf, &keys)?
    };
    let mut key = String::new();
    if native && !batches[0].series.is_empty() && archives() {
        key = format!(
            "profiles/{}/{}/{}.pprof",
            Uuid::parse_str(p).map_err(internal)?,
            Utc::now().format("%Y%m%d"),
            Uuid::new_v4()
        );
    }
    let samples: usize = batches
        .iter()
        .map(|b| b.series.values().map(|s| s.samples.len()).sum::<usize>())
        .sum();
    let converted = started.elapsed();
    let _failing = monitoring::error_context(if native {
        "error inserting profiling samples"
    } else {
        "error inserting OTEL profiling samples"
    });
    let mut db = app.store()?;
    let tx = db.transaction()?;
    for b in batches {
        b.persist(&tx, p, &key)?
    }
    #[cfg(feature = "pgch")]
    tx.commit_in_order(&["profiling_stacks", "profiling_samples", "profiles"])?;
    #[cfg(not(feature = "pgch"))]
    tx.commit()?;
    if !key.is_empty() {
        let raw = data.to_vec();
        crate::unwind::detached(move || {
            if let Err(e) = storage::write(&key, &raw) {
                monitoring::capture(format!("failed to write profile archive (key={key}): {e}"));
            }
        });
    }
    let (signal, table) = if native {
        ("native", "profiles")
    } else {
        ("profiles", "profiling_samples")
    };
    monitoring::ingest_batch(
        signal,
        table,
        converted,
        started.elapsed() - converted,
        samples,
        data.len(),
    );
    if c.protobuf && !native {
        return Ok(([("content-type", "application/x-protobuf")], "").into_response());
    }
    if !native {
        return Ok(ingest::accepted());
    }
    Ok(Json(json!({})).into_response())
}
pub fn agent(c: &Call) -> bool {
    c.method == "POST"
        && matches!(
            c.path.as_str(),
            "profiles/grouped"
                | "profiles/series"
                | "profiles/series/breakdown"
                | "profiles/labels"
                | "profiles/types"
                | "profiles/dimensions"
                | "profiles/top"
                | "profiles/flamegraph"
        )
}
