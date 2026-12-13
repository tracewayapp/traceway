use super::*;
use metrics::histogram::{Histogram, dimensions};
pub(crate) type Histograms = BTreeMap<Labels, Vec<(i64, Histogram)>>;
type Values = BTreeMap<Labels, Histogram>;

pub fn load(
    db: &telemetry::Connection,
    id: &str,
    start: i64,
    end: i64,
    filters: &Query,
    metadata: bool,
) -> Result<Histograms> {
    let buckets = if cfg!(feature = "pgch") {
        "toJSONString(mapFromArrays(tupleElement(buckets,1),tupleElement(buckets,2)))"
    } else {
        "buckets"
    };
    let cols = if metadata {
        format!("DISTINCT name,{}", dimensions())
    } else {
        format!(
            "name,{},recorded_at,cnt,total,zero_cnt,{buckets}",
            dimensions()
        )
    };
    let order = if metadata {
        "LIMIT 100001"
    } else {
        "ORDER BY recorded_at LIMIT 5000001"
    };
    let sql = format!(
        "SELECT {cols} FROM metric_histograms WHERE project_id=? AND recorded_at BETWEEN ? AND ? {order}"
    );
    let mut stmt = db.prepare(&sql)?;
    let mut rows = stmt.query(telemetry::params![
        id,
        timestamp(start.saturating_sub(60000))?,
        timestamp(end)?
    ])?;
    let mut data = Histograms::new();
    let mut remaining = 5_000_000usize;
    while let Some(row) = rows.next()? {
        let mut labels: Labels = serde_json::from_value(row.get(1)?).map_err(internal)?;
        if filters.iter().any(|(k, v)| labels.get(k) != Some(v)) {
            continue;
        }
        labels.retain(|_, v| !v.is_empty());
        labels.insert("__name__".into(), row.get(0)?);
        if metadata {
            data.entry(labels).or_default();
            continue;
        }
        let at = date(&display_date(row.get(2)?))?
            .timestamp_millis()
            .div_euclid(60000)
            * 60000
            + 60000;
        if at <= start || at > end {
            continue;
        }
        let h = Histogram {
            count: row.get(3)?,
            total: row.get(4)?,
            zero: row.get(5)?,
            buckets: serde_json::from_str(&row.get::<_, String>(6)?).map_err(internal)?,
            ..Default::default()
        };
        if h.count <= 0. {
            continue;
        }
        let points = data.entry(labels).or_default();
        if let Some((prev, last)) = points.last_mut()
            && *prev == at
        {
            remaining = remaining
                .checked_sub(h.buckets.len())
                .ok_or(validation("too many samples"))?;
            last.merge(h);
        } else {
            // The store contains delta histograms. Prometheus reads cumulative samples at bucket ends.
            let mut next = points.last().map(|(_, h)| h.clone()).unwrap_or_default();
            next.merge(h);
            remaining = remaining
                .checked_sub(10 + next.buckets.len())
                .ok_or(validation("too many samples"))?;
            points.push((at, next));
        }
    }
    Ok(data)
}

fn bounds(i: i32) -> (f64, f64) {
    let x = i as f64 / 8.;
    (x.exp2(), (x + 0.125).exp2())
}
pub fn sample(t: i64, h: &Histogram) -> Value {
    let mut buckets = vec![];
    if h.zero > 0. {
        buckets.push(json!([3, "0", "0", number(h.zero)]))
    }
    for (&i, &n) in &h.buckets {
        if n != 0. {
            let (lo, hi) = bounds(i);
            buckets.push(json!([0, number(lo), number(hi), number(n)]));
        }
    }
    let mut v = json!({"count":number(h.count),"sum":number(h.total)});
    if !buckets.is_empty() {
        v["buckets"] = json!(buckets)
    }
    json!([seconds(t), v])
}

fn scale(h: &mut Histogram, k: f64) {
    h.count *= k;
    h.total *= k;
    h.zero *= k;
    for n in h.buckets.values_mut() {
        *n *= k
    }
}
fn fraction(h: &Histogram, x: f64) -> f64 {
    if x.is_nan() {
        return f64::NAN;
    }
    if x < 0. {
        return 0.;
    }
    let mut n = h.zero;
    for (&i, &count) in &h.buckets {
        let (lo, hi) = bounds(i);
        if x <= lo {
            break;
        }
        if x < hi {
            n += count * (x.log2() * 8. - i as f64);
            break;
        }
        n += count;
    }
    n / h.count
}
fn quantile(h: &Histogram, q: f64) -> f64 {
    if q < 0. {
        return f64::NEG_INFINITY;
    }
    if q > 1. {
        return f64::INFINITY;
    }
    if h.count <= 0. || q.is_nan() {
        return f64::NAN;
    }
    let mut rank = q * h.count;
    if h.zero > 0. && rank <= h.zero {
        return 0.;
    }
    rank -= h.zero;
    let mut upper = 0.;
    for (&i, &n) in &h.buckets {
        if n <= 0. {
            continue;
        }
        let (lo, hi) = bounds(i);
        if rank <= n {
            return lo * (hi / lo).powf(rank / n);
        }
        upper = hi;
        rank -= n;
    }
    upper
}
fn reduce(
    op: &str,
    points: &[(i64, Histogram)],
    end: i64,
    width: i64,
) -> Result<Option<Histogram>> {
    if points.is_empty() {
        return Ok(None);
    }
    match op {
        "sum_over_time" | "avg_over_time" => {
            let mut out = Histogram::default();
            for (_, h) in points {
                out.merge(h.clone())
            }
            if op == "avg_over_time" {
                scale(&mut out, 1. / points.len() as f64)
            }
            Ok(Some(out))
        }
        "last_over_time" => Ok(points.last().map(|p| p.1.clone())),
        "rate" | "irate" | "increase" | "delta" | "idelta" if points.len() > 1 => {
            let counts = points
                .iter()
                .map(|(t, h)| (*t, h.count))
                .collect::<Vec<_>>();
            let Some(delta) = range_value(op, &counts, end, width, false, 0.)? else {
                return Ok(None);
            };
            let mut out = points.last().unwrap().1.clone();
            let mut first = points[if matches!(op, "irate" | "idelta") {
                points.len() - 2
            } else {
                0
            }]
            .1
            .clone();
            scale(&mut first, -1.);
            out.merge(first);
            if out.count > 0. {
                let k = delta / out.count;
                scale(&mut out, k)
            }
            Ok(Some(out))
        }
        _ => Ok(None),
    }
}

impl Eval<'_> {
    pub(super) fn hist_select(
        &mut self,
        v: &VectorSelector,
        t: i64,
        range: i64,
        instant: bool,
    ) -> Result<Histograms> {
        let mut out = Histograms::new();
        let t = selector_time(v, self.window, t)?;
        let exact = v
            .name
            .as_ref()
            .is_some_and(|s| self.histograms.keys().any(|m| m.get("__name__") == Some(s)));
        for (m, points) in self.histograms {
            let Some(labels) = selector_labels(v, m, exact, false) else {
                continue;
            };
            let lo = points.partition_point(|p| p.0 <= t - range);
            let hi = points.partition_point(|p| p.0 <= t);
            if hi <= lo {
                continue;
            }
            let lo = if instant { hi - 1 } else { lo };
            self.remaining = self
                .remaining
                .checked_sub(hi - lo)
                .ok_or(validation("too many query samples"))?;
            out.insert(labels, points[lo..hi].to_vec());
            if out.len() > 10000 {
                return Err(validation("too many series"));
            }
        }
        Ok(out)
    }
    pub(super) fn hist_eval(&mut self, e: &Expr, t: i64) -> Result<Values> {
        let mut result = Values::new();
        if self.histograms.is_empty() {
            return Ok(result);
        }
        match e {
            Expr::Paren(p) => return self.hist_eval(&p.expr, t),
            Expr::VectorSelector(v) => {
                for (m, mut points) in self.hist_select(v, t, self.window.lookback, true)? {
                    if let Some((_, h)) = points.pop() {
                        result.insert(m, h);
                    }
                }
            }
            Expr::Aggregate(a) if matches!(a.op.to_string().as_str(), "sum" | "avg") => {
                let mut counts = BTreeMap::<Labels, usize>::new();
                for (mut m, h) in self.hist_eval(&a.expr, t)? {
                    m.retain(|k, _| match &a.modifier {
                        None => false,
                        Some(LabelModifier::Include(keys)) => keys.labels.contains(k),
                        Some(LabelModifier::Exclude(keys)) => {
                            k != "__name__" && !keys.labels.contains(k)
                        }
                    });
                    *counts.entry(m.clone()).or_default() += 1;
                    result.entry(m).or_default().merge(h)
                }
                if a.op.to_string() == "avg" {
                    for (m, h) in &mut result {
                        scale(h, 1. / counts[m] as f64)
                    }
                }
            }
            Expr::Call(f)
                if let Some(Expr::MatrixSelector(r)) = f.args.args.first().map(|a| &**a) =>
            {
                let width = r.range.as_millis() as i64;
                let end = selector_time(&r.vs, self.window, t)?;
                for (mut m, points) in self.hist_select(&r.vs, t, width, false)? {
                    if let Some(h) = reduce(f.func.name, &points, end, width)? {
                        if f.func.name != "last_over_time" {
                            m.remove("__name__");
                        }
                        result.insert(m, h);
                    }
                }
            }
            _ => {}
        }
        Ok(result)
    }
    pub(super) fn hist_function(&mut self, f: &parser::Call, t: i64) -> Result<Vector> {
        let args = &f.args.args;
        let op = f.func.name;
        let mut params = vec![];
        let (expr, scalars) = args.split_last().ok_or_else(invalid)?;
        for arg in scalars {
            params.push(self.scalar(arg, t)?)
        }
        let mut result = vec![];
        for (mut m, h) in self.hist_eval(expr, t)? {
            m.remove("__name__");
            let x = match op {
                "histogram_count" => h.count,
                "histogram_sum" => h.total,
                "histogram_avg" => h.total / h.count,
                "histogram_quantile" => quantile(&h, params[0]),
                "histogram_fraction" => {
                    if params[0] >= params[1] {
                        0.
                    } else {
                        fraction(&h, params[1]) - fraction(&h, params[0])
                    }
                }
                "histogram_stdvar" | "histogram_stddev" => {
                    let mean = h.total / h.count;
                    let variance = (h.zero * mean * mean
                        + h.buckets
                            .iter()
                            .map(|(&i, n)| {
                                let (lo, hi) = bounds(i);
                                n * ((lo * hi).sqrt() - mean).powi(2)
                            })
                            .sum::<f64>())
                        / h.count;
                    if op == "histogram_stddev" {
                        variance.sqrt()
                    } else {
                        variance
                    }
                }
                _ => return Err(validation("unsupported histogram function")),
            };
            result.push((m, x));
        }
        Ok(result)
    }
}
