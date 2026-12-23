use super::*;
use opentelemetry_proto::tonic::metrics::v1::{ExponentialHistogramDataPoint, HistogramDataPoint};
use std::sync::LazyLock;

#[derive(Default, Clone)]
pub struct Histogram {
    pub(crate) count: f64,
    pub(crate) total: f64,
    pub(crate) min: f64,
    pub(crate) max: f64,
    pub(crate) zero: f64,
    /// The sum of the squared sample weights, which says how much evidence the count is.
    pub(crate) squares: f64,
    pub(crate) buckets: BTreeMap<i32, f64>,
}

fn bound(i: i32) -> f64 {
    (i as f64 / 8.).exp2()
}

impl Histogram {
    fn finish(&mut self, sum: Option<f64>, min: Option<f64>, max: Option<f64>) {
        self.count = self.zero + self.buckets.values().sum::<f64>();
        self.squares = self.count;
        // A sum or an extreme that is no number would spoil every distribution merged with this one.
        let sum = sum.filter(|v| v.is_finite());
        self.total = sum.unwrap_or_else(|| {
            self.buckets
                .iter()
                .map(|(&i, n)| n * (bound(i) * bound(i + 1)).sqrt())
                .sum()
        });
        let range = min.zip(max);
        let range = range.filter(|(l, h)| l <= h && l.is_finite() && h.is_finite());
        (self.min, self.max) = range.unwrap_or_else(|| {
            (
                if self.zero > 0. {
                    0.
                } else {
                    self.buckets.keys().next().map_or(0., |&i| bound(i))
                },
                self.buckets
                    .keys()
                    .next_back()
                    .map_or(0., |&i| bound(i + 1)),
            )
        });
    }
    pub fn explicit(p: &HistogramDataPoint) -> Self {
        let mut h = Self::default();
        let bounds = &p.explicit_bounds;
        let range = p.min.zip(p.max);
        for (i, &n) in p.bucket_counts.iter().enumerate() {
            if n == 0 {
                continue;
            }
            let x = if bounds.is_empty() {
                0.
            } else if i == 0 {
                let b = bounds[0];
                range
                    .filter(|&(l, _)| l > 0. && l < b)
                    .map_or(b, |(l, _)| (l * b).sqrt())
            } else if i >= bounds.len() {
                let b = bounds[bounds.len() - 1];
                range
                    .filter(|&(_, u)| u > b)
                    .map_or(b, |(_, u)| (u * b).sqrt())
            } else if bounds[i - 1] > 0. {
                (bounds[i - 1] * bounds[i]).sqrt()
            } else {
                bounds[i] / 2.
            };
            if x < 1e-6 || x.is_nan() {
                h.zero += n as f64
            } else {
                let index = (x.min(1e12).log2() * 8.).ceil() as i32 - 1;
                *h.buckets.entry(index).or_default() += n as f64;
            }
        }
        h.finish(p.sum, p.min, p.max);
        h
    }
    pub fn exponential(p: &ExponentialHistogramDataPoint) -> Self {
        let mut h = Self {
            zero: p.zero_count as f64,
            ..Self::default()
        };
        if let Some(b) = &p.positive {
            let shift = p.scale.saturating_sub(3);
            for (i, &n) in b.bucket_counts.iter().enumerate() {
                if n == 0 || shift < -20 {
                    continue;
                }
                let index = b.offset as i64 + i as i64;
                let k = if shift >= 0 {
                    index >> shift.min(31)
                } else {
                    (index << (-shift)) + ((1i64 << (-shift)) - 1) / 2
                };
                if (-8192..8191).contains(&k) {
                    *h.buckets.entry(k as i32).or_default() += n as f64
                }
            }
        }
        h.finish(p.sum, p.min, p.max);
        h
    }
    fn subtract(&mut self, old: &Self) {
        if self.count < old.count
            || self.zero < old.zero
            || self
                .buckets
                .iter()
                .any(|(i, n)| old.buckets.get(i).is_some_and(|prev| prev > n))
        {
            return;
        }
        self.count -= old.count;
        self.total -= old.total;
        self.zero -= old.zero;
        self.squares = (self.squares - old.squares).max(0.);
        self.buckets.retain(|i, n| {
            *n -= old.buckets.get(i).copied().unwrap_or_default();
            *n > 0.
        });
    }
    pub(crate) fn merge(&mut self, row: Self) {
        if self.count == 0. {
            *self = row;
            return;
        }
        self.count += row.count;
        self.total += row.total;
        self.zero += row.zero;
        self.squares += row.squares;
        self.min = self.min.min(row.min);
        self.max = self.max.max(row.max);
        for (i, n) in row.buckets {
            *self.buckets.entry(i).or_default() += n;
        }
    }
    pub(crate) fn scale(&mut self, k: f64) {
        self.count *= k;
        self.total *= k;
        self.zero *= k;
        self.squares *= k * k;
        for n in self.buckets.values_mut() {
            *n *= k
        }
    }
    /// Division by zero leaves no buckets, as in Prometheus.
    pub(crate) fn divide(&mut self, k: f64) {
        self.count /= k;
        self.total /= k;
        self.zero /= k;
        self.squares /= k * k;
        if k == 0. {
            self.buckets.clear()
        }
        for n in self.buckets.values_mut() {
            *n /= k
        }
    }
    /// How many unweighted samples are as much evidence: weighting must not manufacture any.
    pub(crate) fn effective(&self) -> f64 {
        if self.squares > 0. {
            self.count * self.count / self.squares
        } else {
            self.count
        }
    }
    /// Where the percentile of the whole population lies with about 95% confidence.
    pub(crate) fn interval(&self, q: f64) -> (f64, f64) {
        let spread = 1.96 * (q * (1. - q) / self.effective()).sqrt();
        (
            self.percentile((q - spread).max(0.)),
            self.percentile((q + spread).min(1.)),
        )
    }
    pub(crate) fn aggregate(&self, agg: &str, threshold: f64) -> f64 {
        match agg {
            "count" => self.count,
            "sum" => self.total,
            "min" => self.min,
            "max" => self.max,
            "good_ratio" => self.ratio(threshold),
            "" | "avg" => self.total / self.count,
            _ => self.percentile(agg[1..].parse::<f64>().unwrap_or_default() / 100.),
        }
    }
    pub(crate) fn percentile(&self, q: f64) -> f64 {
        if self.count <= 0. {
            return 0.;
        }
        let rank = q * self.count;
        let mut seen = self.zero;
        if rank <= seen {
            return self.min.min(self.max).max(0.);
        }
        let mut value = self.max;
        for (&i, &n) in &self.buckets {
            if seen + n >= rank {
                value = bound(i) * (bound(i + 1) / bound(i)).powf((rank - seen) / n);
                break;
            }
            seen += n;
        }
        value.max(self.min).min(self.max)
    }
    pub(crate) fn ratio(&self, threshold: f64) -> f64 {
        if threshold < self.min {
            return 0.;
        }
        if threshold >= self.max {
            return 1.;
        }
        let mut good = self.zero;
        for (&i, &n) in &self.buckets {
            if threshold <= bound(i) {
                break;
            }
            good += n * ((threshold / bound(i)).log2() * 8.).min(1.);
        }
        (good / self.count).min(1.)
    }
}

type Key = (String, String, String);
#[derive(Default)]
pub struct Cache(HashMap<Key, (Instant, Histogram)>);

#[derive(Default)]
pub struct Batch {
    seen: HashMap<Key, Histogram>,
    rows: Vec<(String, Dims, u64, Histogram)>,
}

pub struct Sample<'a> {
    pub project: &'a str,
    pub name: &'a str,
    pub tags: &'a BTreeMap<String, String>,
    pub time: u64,
    pub cumulative: bool,
}

impl Batch {
    pub fn add(&mut self, cache: &Cache, s: Sample<'_>, mut h: Histogram) {
        if h.count <= 0. {
            return;
        }
        if s.cumulative {
            let key = (s.project.into(), s.name.into(), json!(s.tags).to_string());
            let prev = self
                .seen
                .insert(key.clone(), h.clone())
                .or_else(|| cache.0.get(&key).map(|p| p.1.clone()));
            let Some(prev) = prev else { return };
            h.subtract(&prev);
            if h.count <= 0. {
                return;
            }
        }
        self.rows.push((s.name.into(), s.tags.clone(), s.time, h));
    }
    pub fn store(&mut self, db: &telemetry::Connection, project: &str) -> Result<()> {
        let mut rows = Writer::new(db);
        for (name, tags, time, h) in self.rows.drain(..) {
            rows.add(project, &name, &tags, time, h)?;
        }
        rows.finish()
    }
    pub fn commit(self, cache: &mut Cache) -> Undo {
        let mut undo = Undo(Vec::new());
        if self.seen.is_empty() {
            return undo;
        }
        let time = Instant::now();
        if cache.0.len() + self.seen.len() > 50000 {
            cache.0.retain(|_, (t, _)| t.elapsed().as_secs() < 3600)
        }
        for (k, h) in self.seen {
            if cache.0.len() < 50000 || cache.0.contains_key(&k) {
                let before = cache.0.insert(k.clone(), (time, h));
                undo.0.push((k, time, before));
            }
        }
        undo
    }
}

/// What a batch replaced in the cache.
pub struct Undo(Vec<Replaced>);
type Replaced = (Key, Instant, Option<(Instant, Histogram)>);
impl Undo {
    /// For a batch that was not stored. A series another upload has moved on since stays as it is.
    pub fn revert(self, cache: &mut Cache) {
        for (key, time, before) in self.0 {
            if cache.0.get(&key).is_none_or(|(at, _)| *at != time) {
                continue;
            }
            match before {
                Some(before) => cache.0.insert(key, before),
                None => cache.0.remove(&key),
            };
        }
    }
}

/// The dimensions ClickHouse keeps in columns of their own; the others stay in the tags map.
const COLUMNS: [(&str, &str); 11] = [
    ("service.version", "release"),
    ("deployment.environment.name", "env"),
    ("os.name", "os"),
    ("os.major", "os_major"),
    ("browser.name", "client"),
    ("browser.major", "client_major"),
    ("device.form_factor", "form_factor"),
    ("device.class", "device_class"),
    ("network.type", "network"),
    ("country", "country"),
    ("url.path", "view"),
];
pub(crate) static DIMENSIONS: LazyLock<String> = LazyLock::new(|| {
    if !cfg!(feature = "pgch") {
        return "dims".into();
    }
    let columns = COLUMNS.map(|(key, column)| format!("'{key}',{column}"));
    format!(
        "mapUpdate(tags,CAST(mapFilter((k,v)->v!='',map({})) AS Map(LowCardinality(String),String)))",
        columns.join(",")
    )
});

/// The finest ClickHouse table that still holds a range, and the seconds a row of it covers.
fn table(from: DateTime<Utc>, to: DateTime<Utc>) -> (&'static str, i64) {
    let day = chrono::Duration::days;
    let (span, age) = (to - from, Utc::now() - from);
    if span <= day(3) && age < day(7) {
        ("metric_histograms", 60)
    } else if span <= day(60) && age < day(90) {
        ("metric_histograms_1h", 3600)
    } else {
        ("metric_histograms_1d", 86400)
    }
}
/// Where to look up which distributions and dimensions a range has.
pub(crate) fn discovery(from: DateTime<Utc>) -> (&'static str, DateTime<Utc>) {
    if cfg!(feature = "pgch") {
        let hour = from.timestamp().div_euclid(3600) * 3600;
        let from = DateTime::from_timestamp(hour, 0).unwrap_or(from);
        ("metric_histograms_1h", from)
    } else {
        ("metric_histograms", from)
    }
}

pub(crate) type Dims = BTreeMap<String, String>;
/// The stored series of the metrics that have at least `least` of them since `from`, by project and name.
pub(crate) fn busy(
    db: &telemetry::Connection,
    from: DateTime<Utc>,
    least: usize,
    limit: usize,
) -> Result<Vec<(String, String, Vec<Dims>)>> {
    let (table, from) = discovery(from);
    // The grain lets SQLite use its (grain_seconds, recorded_at) index.
    let (series, grain) = if cfg!(feature = "pgch") {
        (format!("mapSort({})", *DIMENSIONS), "")
    } else {
        ("dims".into(), "grain_seconds IN (60,3600) AND ")
    };
    let mut stmt = db.prepare(&format!("SELECT CAST(project_id AS TEXT),name FROM {table} WHERE {grain}recorded_at>=? GROUP BY project_id,name HAVING COUNT(DISTINCT {series})>=? LIMIT 200"))?;
    let metrics = stmt
        .query_map(telemetry::params![stamp(from), least as i64], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })?
        .collect::<telemetry::Result<Vec<(String, String)>>>()?;
    let mut stmt = db.prepare(&format!("SELECT DISTINCT {series} FROM {table} WHERE project_id=? AND name=? AND recorded_at>=? LIMIT {limit}"))?;
    let mut out = vec![];
    for (project, name) in metrics {
        let mut dims = vec![];
        let mut rows = stmt.query(telemetry::params![project, name, stamp(from)])?;
        while let Some(row) = rows.next()? {
            let json: String = row.get(0)?;
            dims.push(crate::go_json::from_str(&json).map_err(internal)?)
        }
        drop(rows);
        out.push((project, name, dims));
    }
    Ok(out)
}
pub(crate) struct Row {
    pub at: i64,
    /// The seconds the row covers: the embedded stores fold old minutes into hours.
    pub grain: i64,
    pub dims: Dims,
    pub h: Histogram,
}
pub(crate) fn rows(
    db: &telemetry::Connection,
    id: &str,
    name: &str,
    (from, to): (DateTime<Utc>, DateTime<Utc>),
    mut each: impl FnMut(Row) -> Result<()>,
) -> Result<()> {
    let (table, grain, buckets) = if cfg!(feature = "pgch") {
        let (table, grain) = table(from, to);
        let buckets =
            "toJSONString(mapFromArrays(tupleElement(buckets,1),tupleElement(buckets,2)))";
        (table, grain.to_string(), buckets)
    } else {
        ("metric_histograms", "grain_seconds".into(), "buckets")
    };
    let mut stmt = db.prepare(&format!(
        "SELECT {},{grain},{},cnt,total,min_val,max_val,zero_cnt,CASE WHEN weight_squares>0 THEN weight_squares ELSE cnt*1000 END,{buckets} FROM {table} WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?",
        telemetry::epoch("recorded_at"),
        *DIMENSIONS
    ))?;
    let mut rows = stmt.query(telemetry::params![id, name, stamp(from), stamp(to)])?;
    while let Some(row) = rows.next()? {
        let json = |i| -> Result<String> { Ok(row.get(i)?) };
        let h = Histogram {
            count: row.get(3)?,
            total: row.get(4)?,
            min: row.get(5)?,
            max: row.get(6)?,
            zero: row.get(7)?,
            squares: row.get(8)?,
            buckets: crate::go_json::from_str(&json(9)?).map_err(internal)?,
        };
        if h.count > 0. {
            each(Row {
                at: row.get(0)?,
                grain: row.get(1)?,
                dims: crate::go_json::from_str(&json(2)?).map_err(internal)?,
                h,
            })?
        }
    }
    Ok(())
}
pub(crate) fn matches(dims: &Dims, key: &str, value: &str) -> bool {
    dims.get(key).map_or("", String::as_str) == value
}

/// The histogram of each step, with the seconds the coarsest row in it covers.
pub(crate) type Points = BTreeMap<i64, (Histogram, i64)>;
/// Merges rows by group and step. `group` names a row's group, or leaves the row out. Past `max`
/// groups the busiest are kept, and the answer says so.
pub(crate) fn groups<K: Ord>(
    db: &telemetry::Connection,
    id: &str,
    name: &str,
    range: (DateTime<Utc>, DateTime<Utc>),
    step: i64,
    max: usize,
    mut group: impl FnMut(&Dims) -> Result<Option<K>>,
) -> Result<(BTreeMap<K, Points>, bool)> {
    let mut groups = BTreeMap::<K, (f64, Points)>::new();
    let mut truncated = false;
    rows(db, id, name, range, |row| {
        let Some(key) = group(&row.dims)? else {
            return Ok(());
        };
        if groups.len() >= max.saturating_mul(2).max(max.saturating_add(2000))
            && !groups.contains_key(&key)
        {
            truncated = true;
            return Ok(());
        }
        let (count, points) = groups.entry(key).or_default();
        *count += row.h.count;
        let point = points.entry(row.at.div_euclid(step) * step).or_default();
        point.0.merge(row.h);
        point.1 = point.1.max(row.grain);
        Ok(())
    })?;
    let mut busiest: Vec<_> = groups.into_iter().collect();
    if busiest.len() > max {
        truncated = true;
        busiest.sort_by(|a, b| b.1.0.total_cmp(&a.1.0));
        busiest.truncate(max);
    }
    let groups = busiest.into_iter().map(|(key, (_, points))| (key, points));
    Ok((groups.collect(), truncated))
}

/// Divides what covers more than a step evenly over the steps it covers inside the range, or an
/// hour would stand in the :00 bucket of a 15 minute chart. Only for charts and PromQL's running
/// totals: what counts events (SLOs, alerts) reads the points as stored.
pub(crate) fn spread(points: Points, step: i64, from: i64, to: i64) -> BTreeMap<i64, Histogram> {
    let mut out = BTreeMap::<i64, Histogram>::new();
    let range = from.div_euclid(step) * step..=to;
    for (at, (mut h, grain)) in points {
        let mut steps = vec![at];
        if grain > step {
            steps = (at..at + grain).step_by(step as usize).collect();
            steps.retain(|t| range.contains(t));
            if steps.is_empty() {
                steps.push(at)
            }
            h.scale(1. / steps.len() as f64);
        }
        for t in steps {
            out.entry(t).or_default().merge(h.clone())
        }
    }
    out
}

pub(super) fn query(
    db: &telemetry::Connection,
    id: &str,
    q: &RequestBody,
    item: &Item,
    interval: i64,
    unit: &str,
    deadline: Instant,
) -> Result {
    let agg = item.aggregation.as_str();
    let good = item.threshold.or(client_metrics::good(&item.name));
    let unit = match agg {
        "count" => "count",
        "rate" => "count/s",
        "good_ratio" if good.is_some() => "1",
        "good_ratio" => {
            return Err(validation(
                "good_ratio needs a threshold: the share of observations at or under it",
            ));
        }
        "" | "avg" | "sum" | "min" | "max" | "p50" | "p75" | "p90" | "p95" | "p99" => unit,
        "last" => {
            return Err(validation(&format!(
                "{} is a distribution; last does not apply to it. Use a percentile, avg, min, max, sum, count or rate",
                item.name
            )));
        }
        _ => return Err(validation("unknown aggregation")),
    };
    let step = interval * 60;
    let filters = item.tag_filters.as_ref();
    let (data, truncated) = groups(
        db,
        id,
        &item.name,
        (q.from, q.to),
        step,
        MAX_GROUPS,
        |dims| {
            timed_out(deadline)?;
            if !filters
                .into_iter()
                .flatten()
                .all(|(k, v)| matches(dims, k, v))
            {
                return Ok(None);
            }
            Ok(Some(if item.group_by.is_empty() {
                "__all__".into()
            } else {
                let value = dims.get(&item.group_by).filter(|v| !v.is_empty());
                value.cloned().unwrap_or("(empty)".into())
            }))
        },
    )?;
    let mut series = BTreeMap::<String, Vec<Value>>::new();
    for (label, mut points) in data {
        // Like Go, a whole-range series of one bucket keeps that bucket's time; more are merged at `from`.
        let mut merged = None;
        if q.whole_range && points.len() > 1 {
            let mut all = Histogram::default();
            for (h, _) in std::mem::take(&mut points).into_values() {
                all.merge(h)
            }
            merged = Some(all);
        }
        let points = if q.whole_range {
            points.into_iter().map(|(t, (h, _))| (t, h)).collect()
        } else {
            spread(points, step, q.from.timestamp(), q.to.timestamp())
        };
        let points = points
            .into_iter()
            .map(|(t, h)| (DateTime::<Utc>::from_timestamp(t, 0), h))
            .chain(merged.map(|h| (Some(q.from), h)))
            .map(|(t, h)| {
                let value = if agg == "rate" {
                    h.count / step as f64
                } else {
                    h.aggregate(agg, good.unwrap_or_default())
                };
                json!({"timestamp":t,"value":value})
            });
        series.insert(label, points.collect());
    }
    let mut res = json!({"name":item.name,"unit":unit,"series":series});
    if truncated {
        res["truncatedGroups"] = json!(true)
    }
    Ok(res)
}

static FIELDS: LazyLock<String> = LazyLock::new(|| {
    let dims = if cfg!(feature = "pgch") {
        format!("{},tags", COLUMNS.map(|(_, column)| column).join(","))
    } else {
        "dims".into()
    };
    format!(
        "project_id,name,recorded_at,{dims},buckets,cnt,total,min_val,max_val,zero_cnt,weight_squares"
    )
});
pub(crate) struct Writer<'a>(telemetry::Inserter<'a>);
impl<'a> Writer<'a> {
    pub fn new(db: &'a telemetry::Connection) -> Self {
        Self(telemetry::Inserter::new(
            db,
            "metric_histograms",
            FIELDS.as_str(),
        ))
    }
    pub fn add(
        &mut self,
        project: &str,
        name: &str,
        tags: &Dims,
        time: u64,
        h: Histogram,
    ) -> Result<()> {
        let seconds = if time == 0 {
            Utc::now().timestamp()
        } else {
            (time / 1_000_000_000) as i64
        };
        let at = DateTime::from_timestamp(seconds.div_euclid(60) * 60, 0).ok_or_else(invalid)?;
        let mut values = vec![project.to_owned(), name.to_owned()];
        let buckets = if cfg!(feature = "pgch") {
            values.push(at.format("%Y-%m-%d %H:%M:%S").to_string());
            let mut tags = tags.clone();
            values.extend(COLUMNS.map(|(key, _)| tags.remove(key).unwrap_or_default()));
            values.push(json!(tags).to_string());
            format!(
                "({:?},{:?})",
                h.buckets.keys().collect::<Vec<_>>(),
                h.buckets.values().collect::<Vec<_>>()
            )
        } else {
            values.extend([stamp(at), json!(tags).to_string()]);
            json!(h.buckets).to_string()
        };
        values.push(buckets);
        let numbers = [h.count, h.total, h.min, h.max, h.zero, h.squares];
        let row = values.iter().map(|v| v as &dyn telemetry::ToSql);
        let row = row.chain(numbers.iter().map(|n| n as &dyn telemetry::ToSql));
        Ok(self.0.add(&row.collect::<Vec<_>>())?)
    }
    pub fn finish(self) -> Result<()> {
        Ok(self.0.finish()?)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn percentiles_stay_within_the_observed_range() {
        let mut h = Histogram {
            count: 4.,
            total: 10.,
            min: 2.1,
            max: 2.15,
            buckets: BTreeMap::from([(8, 4.)]),
            ..Default::default()
        };
        assert_eq!(h.percentile(0.01), 2.1);
        assert_eq!(h.percentile(0.99), 2.15);
        assert_eq!(Histogram::default().percentile(0.5), 0.);
        h.zero = 4.;
        h.count = 8.;
        h.min = 3.;
        h.max = 1.;
        assert_eq!(h.percentile(0.25), 1.);
    }

    #[test]
    fn what_is_no_number_leaves_a_distribution_readable() {
        let point = |sum, max, bounds: &[f64]| {
            Histogram::explicit(&HistogramDataPoint {
                sum: Some(sum),
                min: Some(1.),
                max: Some(max),
                explicit_bounds: bounds.into(),
                bucket_counts: vec![1, 2],
                ..Default::default()
            })
        };
        let usual = point(9., 8., &[4.]);
        assert_eq!((usual.total, usual.min, usual.max), (9., 1., 8.));
        for odd in [
            point(f64::NAN, 8., &[4.]),
            point(f64::INFINITY, f64::INFINITY, &[4.]),
        ] {
            assert_eq!(odd.count, 3.);
            assert!(odd.total.is_finite() && odd.max.is_finite());
        }
        assert_eq!(point(9., 8., &[f64::INFINITY]).zero, 0.);
    }
}
