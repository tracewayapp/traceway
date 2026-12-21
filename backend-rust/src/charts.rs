use super::*;

fn finite(v: f64) -> f64 {
    if v.is_nan() {
        0.
    } else {
        v.clamp(-f64::MAX, f64::MAX)
    }
}
const QUANTILES: [f64; 3] = [0.5, 0.95, 0.99];

/// The numbers of one bucket, or of the whole range.
#[derive(Default)]
struct Stats {
    bucket: i64,
    present: i64,
    numeric: i64,
    integral: i64,
    sum: f64,
    min: f64,
    max: f64,
    quantiles: Vec<f64>,
}
impl Stats {
    fn json(&self) -> Value {
        json!({"sum":self.sum,"min":self.min,"max":self.max,"avg":self.sum/self.numeric.max(1) as f64,
            "p50":self.quantiles[0],"p95":self.quantiles[1],"p99":self.quantiles[2]})
    }
}
/// The text `raw` as a number, or NULL when it is not a JSON number a float can hold.
fn number() -> String {
    // As in ingest's JSON; the grammar is spelled without a ?, which would be a parameter.
    let pattern = "^-{0,1}(0|[1-9][0-9]*)([.][0-9]+){0,1}([eE][-+]{0,1}[0-9]+){0,1}$";
    let limit = "1.7976931348623157e308";
    if cfg!(feature = "pgch") {
        format!(
            "if(match(raw,'{pattern}') AND isFinite(toFloat64OrZero(raw)),toFloat64OrZero(raw),NULL)"
        )
    } else if cfg!(feature = "duckdb") {
        format!(
            "CASE WHEN regexp_full_match(raw,'{pattern}') AND abs(TRY_CAST(raw AS DOUBLE))<={limit} THEN TRY_CAST(raw AS DOUBLE) END"
        )
    } else {
        format!(
            "CASE WHEN raw NOT GLOB '*[^0-9eE.+-]*' AND json_valid(raw) AND json_type(raw) IN ('integer','real') AND abs(CAST(raw AS REAL))<={limit} THEN CAST(raw AS REAL) END"
        )
    }
}
/// Summarises the (k, v) rows `values` selects by k; v is NULL where a row has no number.
fn stats(
    db: &telemetry::Connection,
    values: &str,
    args: &[String],
    settings: &str,
) -> telemetry::Result<Vec<Stats>> {
    // An infinite sum or percentile is not a JSON number, and reads NULL from ClickHouse.
    let bounded = |x: String| {
        if cfg!(feature = "pgch") {
            format!(
                "if(isNaN({x}),0,greatest(-1.7976931348623157e308,least(1.7976931348623157e308,{x})))"
            )
        } else {
            x
        }
    };
    let whole = if groups::QUANTILES {
        "floor(v)"
    } else {
        "CAST(v AS INTEGER)"
    };
    let mut columns = vec![bounded("sum(v)".into()), "min(v)".into(), "max(v)".into()];
    columns.extend(QUANTILES.map(|q| bounded(groups::quantile("v", q))));
    let columns: Vec<_> = columns.iter().map(|c| format!("coalesce({c},0)")).collect();
    let mut rows = db
        .prepare(&format!(
            "SELECT k,CAST(count(*) AS BIGINT),CAST(count(v) AS BIGINT),CAST(count(CASE WHEN v={whole} THEN 1 END) AS BIGINT),{} FROM ({values}) AS x GROUP BY k ORDER BY k{settings}",
            columns.join(",")
        ))?
        .query_map(telemetry::params_from_iter(args), |r| {
            let float = |i| Ok::<_, telemetry::Error>(finite(r.get(i)?));
            Ok(Stats {
                bucket: r.get(0)?,
                present: r.get(1)?,
                numeric: r.get(2)?,
                integral: r.get(3)?,
                sum: float(4)?,
                min: float(5)?,
                max: float(6)?,
                quantiles: vec![float(7)?, float(8)?, float(9)?],
            })
        })?
        .collect::<telemetry::Result<Vec<_>>>()?;
    #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
    {
        let mut quantiles = telemetry::quantiles::<i64>(db, values, args, &QUANTILES)?;
        for row in &mut rows {
            if let Some(q) = quantiles.remove(&row.bucket) {
                row.quantiles = q.into_iter().map(finite).collect();
            }
        }
    }
    rows.retain(|r| r.present > 0);
    Ok(rows)
}
/// Equal steps from `start`, of the values or of their logarithms.
struct Bins {
    start: f64,
    width: f64,
    count: usize,
    log: bool,
}
impl Bins {
    fn new(lo: f64, hi: f64, integral: bool, log: bool, target: usize) -> Self {
        let (start, width, count) = if log {
            let low = lo.max(0.001).log10();
            [20., 10., 5., 4., 2., 1.]
                .into_iter()
                .map(|m| {
                    let start = (low * m).floor() / m;
                    (
                        start,
                        1. / m,
                        ((hi.log10() - start) * m + 1e-9).floor() as usize + 1,
                    )
                })
                .find(|v| v.2 <= target || v.1 == 1.)
                .unwrap()
        } else if hi <= lo {
            (if integral { lo } else { lo - 0.5 }, 1., 1)
        } else if (hi - lo).is_infinite() {
            (lo, hi / target as f64 - lo / target as f64, target)
        } else {
            let raw = (hi - lo) / target as f64;
            let base = 10f64.powf(raw.log10().floor());
            let mut width = [1., 2., 2.5, 5., 10.]
                .into_iter()
                .map(|m| m * base)
                .find(|v| *v > 0. && raw <= *v * (1. + 1e-9))
                .unwrap_or(1.);
            if integral {
                width = width.max(1.)
            }
            let start = (lo / width).floor() * width;
            let n = (((hi - start) / width).floor() as usize).min(1000) + 1;
            (start, width, n)
        };
        Self {
            start,
            width,
            count,
            log,
        }
    }
    fn edge(&self, i: usize) -> f64 {
        let v = finite(self.start + i as f64 * self.width);
        if self.log { 10f64.powf(v) } else { v }
    }
    /// How many of the values fall into each bin; those outside count in the nearest.
    #[cfg(any(feature = "duckdb", feature = "pgch"))]
    fn counts(
        &self,
        db: &telemetry::Connection,
        values: &str,
        args: &[String],
        settings: &str,
    ) -> telemetry::Result<Vec<i64>> {
        // An exponent makes a literal a double everywhere.
        let value = if self.log {
            format!("log10(greatest(v,{:e}))", self.edge(0))
        } else {
            "v".into()
        };
        let at = format!("floor(({value}-({:e}))/{:e})", self.start, self.width);
        let last = self.count - 1;
        let at = if cfg!(feature = "pgch") {
            format!("toInt64(greatest(0,least({at},{last})))")
        } else {
            format!("CAST(greatest(0,least({at},{last})) AS BIGINT)")
        };
        let mut counts = vec![0; self.count];
        let mut stmt = db.prepare(&format!(
            "SELECT {at} AS bin,CAST(count(*) AS BIGINT) FROM ({values}) AS x WHERE v IS NOT NULL GROUP BY bin{settings}"
        ))?;
        let mut rows = stmt.query(telemetry::params_from_iter(args))?;
        while let Some(row) = rows.next()? {
            counts[row.get::<_, i64>(0)? as usize] = row.get(1)?;
        }
        Ok(counts)
    }
    // SQLite is built without floor() and log10().
    #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
    fn counts(
        &self,
        db: &telemetry::Connection,
        values: &str,
        args: &[String],
        _: &str,
    ) -> telemetry::Result<Vec<i64>> {
        let mut counts = vec![0; self.count];
        let mut stmt = db.prepare(&format!("SELECT v FROM ({values}) WHERE v IS NOT NULL"))?;
        let mut rows = stmt.query(telemetry::params_from_iter(args))?;
        while let Some(row) = rows.next()? {
            let v: f64 = row.get(0)?;
            let v = if self.log {
                v.max(self.edge(0)).log10()
            } else {
                v
            };
            let at = ((v - self.start) / self.width).floor() as usize;
            counts[at.min(self.count - 1)] += 1;
        }
        Ok(counts)
    }
}
pub const LIMIT: Duration = Duration::from_secs(30);

pub fn target(req: &Value) -> Result<(&'static str, &str)> {
    let attr = &req["attribute"];
    let column = match attr["scope"].as_str() {
        Some("log") => "log_attributes",
        Some("resource") => "resource_attributes",
        Some("scope") => "scope_attributes",
        _ => return Err(validation("attribute.scope must be resource, scope or log")),
    };
    let key = attr["key"].as_str().unwrap_or_default();
    if key.is_empty() {
        return Err(validation("attribute.key is required"));
    }
    if key.len() > 256 {
        return Err(validation("attribute.key must be at most 256 bytes"));
    }
    Ok((column, key))
}
pub fn query(
    db: &telemetry::Connection,
    c: &Call,
    req: &Value,
    source: &str,
    mut args: Vec<String>,
    (from, to): (DateTime<Utc>, DateTime<Utc>),
    until: Instant,
) -> Result {
    let span = c.path.starts_with("spans/");
    let series = c.path.ends_with("series");
    let (ts, key, column) = if span {
        let key = req["attribute"].as_str().unwrap_or_default();
        if key.len() > 256 || key.contains(['"', '\\']) {
            return Err(validation(
                "Attribute keys cannot contain quotes or backslashes.",
            ));
        }
        ("recorded_at", key, "span_attributes")
    } else {
        let (column, key) = target(req)?;
        ("timestamp", key, column)
    };
    let duration = span && key.is_empty();
    let step = logs::interval(
        from.timestamp(),
        to.timestamp(),
        req["maxBuckets"].as_i64().unwrap_or_default(),
    );
    let group = if series {
        telemetry::bucket_of(ts, step)
    } else {
        "CAST(0 AS BIGINT)".into()
    };
    let values = if duration {
        format!("SELECT {group} AS k,duration/1e6 AS v FROM {source}")
    } else {
        args.insert(0, format!("$.{}", json!(key)));
        format!(
            "SELECT k,{} AS v FROM (SELECT {group} AS k,{} AS raw FROM {source}) AS y WHERE raw IS NOT NULL",
            number(),
            telemetry::json_string(column)
        )
    };
    let unread = |e: telemetry::Error| {
        if span {
            spans::unread(e, until)
        } else {
            overdue(
                e.into(),
                until,
                err(
                    504,
                    "Charting this attribute took too long. Narrow the time range or add a filter.",
                ),
            )
        }
    };
    let settings = if span { spans::SETTINGS } else { "" };
    let rows = stats(db, &values, &args, settings).map_err(unread)?;
    let total = |count: fn(&Stats) -> i64| rows.iter().map(count).sum::<i64>();
    let (present, numeric) = (total(|r| r.present), total(|r| r.numeric));
    let mut result = if series {
        let buckets = rows
            .iter()
            .filter(|r| r.numeric > 0)
            .map(|r| {
                let mut stat = r.json();
                stat["start"] = json!(DateTime::from_timestamp(r.bucket, 0));
                stat["count"] = json!(r.numeric);
                crate::go_json::order(
                    &mut stat,
                    &[
                        "start", "count", "sum", "avg", "min", "max", "p50", "p95", "p99",
                    ],
                );
                stat
            })
            .collect::<Vec<_>>();
        json!({"buckets":buckets,"intervalSeconds":step})
    } else {
        let empty = Stats {
            quantiles: vec![0.; QUANTILES.len()],
            ..Default::default()
        };
        let all = rows.first().filter(|r| r.numeric > 0).unwrap_or(&empty);
        let mut result = all.json();
        let integral = numeric > 0 && all.integral == numeric;
        let log = duration && all.max >= 20. * all.min.max(0.001);
        let mut bins = vec![];
        let mut width = 0.;
        if numeric > 0 {
            let n = req["bins"].as_i64().unwrap_or_default();
            let target = if n == 0 { 40 } else { n.clamp(5, 200) as usize };
            let split = Bins::new(all.min, all.max, integral, log, target);
            let counts = split.counts(db, &values, &args, settings).map_err(unread)?;
            for (i, count) in counts.into_iter().enumerate() {
                bins.push(json!({"start":split.edge(i),"end":split.edge(i+1),"count":count}));
            }
            if !log {
                width = split.width
            }
        }
        result["scale"] = json!(if log { "log" } else { "linear" });
        result["integral"] = json!(integral);
        result["binWidth"] = json!(width);
        result["bins"] = json!(bins);
        result
    };
    result["present"] = json!(present);
    result["numeric"] = json!(numeric);
    crate::go_json::order(
        &mut result,
        &[
            "intervalSeconds",
            "present",
            "numeric",
            "integral",
            "min",
            "max",
            "avg",
            "sum",
            "p50",
            "p95",
            "p99",
            "scale",
            "binWidth",
        ],
    );
    Ok(result)
}
