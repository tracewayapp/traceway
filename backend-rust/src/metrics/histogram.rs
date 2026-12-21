use super::*;
use opentelemetry_proto::tonic::metrics::v1::{ExponentialHistogramDataPoint, HistogramDataPoint};

#[derive(Default, Clone)]
pub struct Histogram {
    pub(crate) count: f64,
    pub(crate) total: f64,
    pub(crate) min: f64,
    pub(crate) max: f64,
    pub(crate) zero: f64,
    pub(crate) buckets: BTreeMap<i32, f64>,
}

fn bound(i: i32) -> f64 {
    (i as f64 / 8.).exp2()
}

impl Histogram {
    fn finish(&mut self, sum: Option<f64>, min: Option<f64>, max: Option<f64>) {
        self.count = self.zero + self.buckets.values().sum::<f64>();
        self.total = sum.unwrap_or_else(|| {
            self.buckets
                .iter()
                .map(|(&i, n)| n * (bound(i) * bound(i + 1)).sqrt())
                .sum()
        });
        (self.min, self.max) = min.zip(max).filter(|(l, h)| l <= h).unwrap_or_else(|| {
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
            if x < 1e-6 || !x.is_finite() {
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
        self.min = self.min.min(row.min);
        self.max = self.max.max(row.max);
        for (i, n) in row.buckets {
            *self.buckets.entry(i).or_default() += n;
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
pub struct Batch(HashMap<Key, Histogram>);

pub struct Sample<'a> {
    pub project: &'a str,
    pub name: &'a str,
    pub tags: &'a BTreeMap<String, String>,
    pub time: u64,
    pub cumulative: bool,
}

impl Batch {
    pub fn insert(
        &mut self,
        db: &telemetry::Connection,
        cache: &Cache,
        s: Sample<'_>,
        mut h: Histogram,
    ) -> Result<()> {
        if h.count <= 0. || ![h.min, h.max, h.total].iter().all(|n| n.is_finite()) {
            return Ok(());
        }
        let dims = json!(s.tags).to_string();
        if s.cumulative {
            let key = (s.project.into(), s.name.into(), dims.clone());
            let prev = self
                .0
                .insert(key.clone(), h.clone())
                .or_else(|| cache.0.get(&key).map(|p| p.1.clone()));
            let Some(prev) = prev else { return Ok(()) };
            h.subtract(&prev);
            if h.count <= 0. {
                return Ok(());
            }
        }
        let squares = h.count;
        write(db, s, h, squares)
    }
    pub fn commit(self, cache: &mut Cache) -> Undo {
        let mut undo = Undo(Vec::new());
        if self.0.is_empty() {
            return undo;
        }
        let time = Instant::now();
        if cache.0.len() + self.0.len() > 50000 {
            cache.0.retain(|_, (t, _)| t.elapsed().as_secs() < 3600)
        }
        for (k, h) in self.0 {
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

pub fn dimensions() -> &'static str {
    if cfg!(feature = "pgch") {
        "mapUpdate(tags,mapFilter((k,v)->v!='',map('release',release,'env',env,'os',os,'os_major',os_major,'client',client,'client_major',client_major,'form_factor',form_factor,'device_class',device_class,'network',network,'country',country,'view',view)))"
    } else {
        "dims"
    }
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
    let unit = match agg {
        "count" => "count",
        "rate" => "count/s",
        "good_ratio" if item.threshold.is_some() => "1",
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
    let buckets = if cfg!(feature = "pgch") {
        "toJSONString(mapFromArrays(tupleElement(buckets,1),tupleElement(buckets,2)))"
    } else {
        "buckets"
    };
    let sql = format!(
        "SELECT {},{},cnt,total,min_val,max_val,zero_cnt,{buckets} FROM metric_histograms WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?",
        telemetry::bucket(step),
        dimensions()
    );
    let mut stmt = db.prepare(&sql)?;
    let mut rows = stmt.query(telemetry::params![
        id,
        item.name,
        stamp(q.from),
        stamp(q.to)
    ])?;
    let mut data = BTreeMap::<String, BTreeMap<i64, Histogram>>::new();
    let mut truncated = false;
    while let Some(row) = rows.next()? {
        timed_out(deadline)?;
        let tags: Value = row.get::<_, crate::go_json::Column>(1)?.0;
        if item
            .tag_filters
            .iter()
            .flatten()
            .any(|(k, v)| tags[k] != *v)
        {
            continue;
        }
        let label = if item.group_by.is_empty() {
            "__all__"
        } else {
            tags[&item.group_by]
                .as_str()
                .filter(|s| !s.is_empty())
                .unwrap_or("(empty)")
        };
        if data.len() >= MAX_GROUPS && !data.contains_key(label) {
            truncated = true;
            continue;
        }
        let time: i64 = row.get(0)?;
        let h = Histogram {
            count: row.get(2)?,
            total: row.get(3)?,
            min: row.get(4)?,
            max: row.get(5)?,
            zero: row.get(6)?,
            buckets: crate::go_json::from_str(&row.get::<_, String>(7)?).map_err(internal)?,
        };
        if h.count > 0. {
            data.entry(label.into())
                .or_default()
                .entry(time)
                .or_default()
                .merge(h)
        }
    }
    let mut series = BTreeMap::<String, Vec<Value>>::new();
    for (label, mut points) in data {
        // Like Go, a whole-range series of one bucket keeps that bucket's time; more are merged at `from`.
        let mut merged = None;
        if q.whole_range && points.len() > 1 {
            let mut all = Histogram::default();
            for h in std::mem::take(&mut points).into_values() {
                all.merge(h)
            }
            merged = Some(all);
        }
        let points = points
            .into_iter()
            .map(|(t, h)| (DateTime::<Utc>::from_timestamp(t, 0), h))
            .chain(merged.map(|h| (Some(q.from), h)));
        for (t, h) in points {
            let value = match agg {
                "count" => h.count,
                "sum" => h.total,
                "min" => h.min,
                "max" => h.max,
                "rate" => h.count / step as f64,
                "good_ratio" => h.ratio(item.threshold.unwrap()),
                "" | "avg" => h.total / h.count,
                _ => h.percentile(agg[1..].parse::<f64>().unwrap() / 100.),
            };
            series
                .entry(label.clone())
                .or_default()
                .push(json!({"timestamp":t,"value":value}));
        }
    }
    let mut res = json!({"name":item.name,"unit":unit,"series":series});
    if truncated {
        res["truncatedGroups"] = json!(true)
    }
    Ok(res)
}

pub(crate) fn write(
    db: &telemetry::Connection,
    s: Sample<'_>,
    h: Histogram,
    squares: f64,
) -> Result<()> {
    let dims = json!(s.tags).to_string();
    let seconds = if s.time == 0 {
        Utc::now().timestamp()
    } else {
        (s.time / 1_000_000_000) as i64
    };
    let at = DateTime::from_timestamp(seconds.div_euclid(60) * 60, 0).ok_or_else(invalid)?;
    let (col, buckets, timestamp) = if cfg!(feature = "pgch") {
        (
            "tags",
            format!(
                "({:?},{:?})",
                h.buckets.keys().collect::<Vec<_>>(),
                h.buckets.values().collect::<Vec<_>>()
            ),
            at.format("%Y-%m-%d %H:%M:%S").to_string(),
        )
    } else {
        ("dims", json!(h.buckets).to_string(), stamp(at))
    };
    db.prepare_cached(&format!("INSERT INTO metric_histograms(project_id,name,recorded_at,{col},cnt,total,min_val,max_val,zero_cnt,buckets,weight_squares) VALUES(?,?,?,?,?,?,?,?,?,?,?)"))?.execute(telemetry::params![s.project,s.name,timestamp,dims,h.count,h.total,h.min,h.max,h.zero,buckets,squares])?;
    Ok(())
}
// Advance cumulative baselines only after the telemetry commit succeeds.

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
}
