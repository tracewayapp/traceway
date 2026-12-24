use super::binary::Cell;
use super::*;
use metrics::histogram::Histogram;
pub(crate) type Histograms = BTreeMap<Labels, Vec<(i64, Histogram)>>;
pub(super) type Values = BTreeMap<Labels, Histogram>;

/// Observations at or under this are in the zero bucket.
const ZERO: f64 = 1e-6;
/// Prometheus' bucket boundaries of schema 3 in [0.5, 1).
#[allow(clippy::approx_constant)]
const BOUNDS: [f64; 8] = [
    0.5,
    0.5452538663326288,
    0.5946035575013605,
    0.6484197773255048,
    0.7071067811865475,
    0.7711054127039704,
    0.8408964152537144,
    0.9170040432046711,
];
fn bound(i: i32) -> f64 {
    BOUNDS[(i & 7) as usize] * 2f64.powi((i >> 3) + 1)
}
/// The populated buckets in ascending order as (lower, upper, count).
fn buckets(h: &Histogram) -> Vec<(f64, f64, f64)> {
    let zero = (h.zero > 0.).then_some((-ZERO, ZERO, h.zero));
    let rest = h.buckets.iter().filter(|(_, n)| **n != 0.);
    zero.into_iter()
        .chain(rest.map(|(&i, &n)| (bound(i), bound(i + 1), n)))
        .collect()
}
/// The same, with 0 as the lower bound of the zero bucket when there are only positive ones beside it.
fn ranked(h: &Histogram) -> Vec<(f64, f64, f64)> {
    let mut all = buckets(h);
    if all.len() > 1 && all[0].0 < 0. {
        all[0].0 = 0.
    }
    all
}
pub fn sample(t: i64, h: &Histogram) -> Value {
    let buckets: Vec<_> = buckets(h)
        .into_iter()
        .map(|(lo, hi, n)| {
            let closed = if lo < 0. { 3 } else { 0 };
            json!([closed, number(lo), number(hi), number(n)])
        })
        .collect();
    let mut v = json!({"count":number(h.count),"sum":number(h.total)});
    if !buckets.is_empty() {
        v["buckets"] = json!(buckets)
    }
    json!([seconds(t), v])
}
/// Go's FloatHistogram.String().
pub(super) fn text(h: &Histogram) -> String {
    use crate::ingest::float_text as g;
    let mut out = format!("{{count:{}, sum:{}", g(h.count), g(h.total));
    for (lo, hi, n) in buckets(h) {
        let open = if lo < 0. { '[' } else { '(' };
        out += &format!(", {open}{},{}]:{}", g(lo), g(hi), g(n));
    }
    out + "}"
}

/// How many observations are at or below `x`.
fn below(h: &Histogram, x: f64) -> f64 {
    let mut rank = 0.;
    for (lo, hi, n) in ranked(h) {
        if lo >= x {
            return rank;
        }
        if hi > x {
            return rank
                + n * if lo <= 0. {
                    (x - lo) / (hi - lo)
                } else {
                    (x.log2() - lo.log2()) / (hi.log2() - lo.log2())
                };
        }
        rank += n;
    }
    h.count
}
fn fraction(h: &Histogram, lower: f64, upper: f64) -> f64 {
    if h.count == 0. || lower.is_nan() || upper.is_nan() {
        return f64::NAN;
    }
    if lower >= upper {
        return 0.;
    }
    (below(h, upper) - below(h, lower)) / h.count
}
fn quantile(h: &Histogram, q: f64) -> f64 {
    if q < 0. {
        return f64::NEG_INFINITY;
    }
    if q > 1. {
        return f64::INFINITY;
    }
    if h.count == 0. || q.is_nan() {
        return f64::NAN;
    }
    // Prometheus counts from the nearer end, which decides between two buckets at their boundary.
    let forward = h.total.is_nan() || q < 0.5;
    let mut buckets = ranked(h);
    if !forward {
        buckets.reverse()
    }
    let mut rank = if forward { q } else { 1. - q } * h.count;
    let mut count = 0.;
    let (mut lo, mut hi, mut n) = (0., 0., 0.);
    for bucket in buckets {
        (lo, hi, n) = bucket;
        count += n;
        if count >= rank {
            break;
        }
    }
    count = count.min(h.count);
    if count < rank {
        return if h.total.is_nan() { f64::NAN } else { hi };
    }
    rank = if forward {
        rank - (count - n)
    } else {
        count - rank
    };
    let part = rank / n;
    if lo <= 0. {
        return lo + (hi - lo) * part;
    }
    (lo.log2() + (hi.log2() - lo.log2()) * part).exp2()
}
fn spread(h: &Histogram) -> f64 {
    let mean = h.total / h.count;
    let sum: f64 = buckets(h)
        .into_iter()
        .map(|(lo, hi, n)| {
            let middle = if lo < 0. { 0. } else { (lo * hi).sqrt() };
            n * (middle - mean).powi(2)
        })
        .sum();
    sum / h.count
}

pub(crate) fn same(a: &Histogram, b: &Histogram) -> bool {
    (a.count, a.total, a.zero) == (b.count, b.total, b.zero) && a.buckets == b.buckets
}
fn reset(before: &Histogram, after: &Histogram) -> bool {
    after.count < before.count
        || after.zero < before.zero
        || before
            .buckets
            .iter()
            .any(|(i, n)| after.buckets.get(i).copied().unwrap_or_default() < *n)
}
/// What a range function makes of a series of histograms.
pub(super) fn reduce(
    op: &str,
    points: &[(i64, Histogram)],
    end: i64,
    width: i64,
) -> Result<Option<Cell>> {
    let (Some((_, first)), Some((_, last))) = (points.first(), points.last()) else {
        return Ok(None);
    };
    let count = |differ: fn(&Histogram, &Histogram) -> bool| {
        let pairs = points.windows(2).filter(|p| differ(&p[0].1, &p[1].1));
        Ok(Some(Cell::Float(pairs.count() as f64)))
    };
    let out = match op {
        "sum_over_time" | "avg_over_time" => {
            let mut out = Histogram::default();
            for (_, h) in points {
                out.merge(h.clone())
            }
            if op == "avg_over_time" {
                out.divide(points.len() as f64)
            }
            out
        }
        "first_over_time" => first.clone(),
        "last_over_time" => last.clone(),
        "changes" => return count(|a, b| !same(a, b)),
        "resets" => return count(reset),
        "rate" | "irate" | "increase" | "delta" | "idelta" => {
            let counts: Vec<_> = points.iter().map(|(t, h)| (*t, h.count)).collect();
            let Some((factor, per)) = growth(op, &counts, end, width) else {
                return Ok(None);
            };
            let from = if matches!(op, "irate" | "idelta") {
                points.len() - 2
            } else {
                0
            };
            let mut out = last.clone();
            let mut start = points[from].1.clone();
            start.scale(-1.);
            out.merge(start);
            if !matches!(op, "delta" | "idelta") {
                for pair in points[from..].windows(2) {
                    if reset(&pair[0].1, &pair[1].1) {
                        out.merge(pair[0].1.clone())
                    }
                }
            }
            out.scale(factor);
            out.divide(per);
            out
        }
        _ => return Ok(None),
    };
    Ok(Some(Cell::Hist(out.into())))
}
/// The two histograms an anchored or smoothed range starts and ends with, and for `changes` and
/// `resets` all that is in between.
pub(super) fn boundaries(
    points: &[(i64, Histogram)],
    start: i64,
    end: i64,
    smooth: bool,
    op: &str,
) -> Vec<(i64, Histogram)> {
    let mut last = points.len() - 1;
    let first = points[..last]
        .partition_point(|p| p.0 <= start)
        .saturating_sub(1);
    if smooth {
        last = points[..last].partition_point(|p| p.0 < end)
    }
    if points[last].0 <= start || smooth && points[first].0 > end {
        return vec![];
    }
    if matches!(op, "changes" | "resets") {
        return points[first..].to_vec();
    }
    let between = |i: usize, at: i64| {
        let ((t, a), (u, b)) = (&points[i], &points[i + 1]);
        let part = (at - t) as f64 / (u - t) as f64;
        let (mut a, mut b) = (a.clone(), b.clone());
        a.scale(1. - part);
        b.scale(part);
        a.merge(b);
        a
    };
    let left = if smooth && points[first].0 < start {
        between(first, start)
    } else {
        points[first].1.clone()
    };
    let right = if smooth && last > 0 && points[last].0 > end {
        between(last - 1, end)
    } else {
        points[last].1.clone()
    };
    vec![(start, left), (end, right)]
}

pub(super) fn group(a: &parser::AggregateExpr, values: Values) -> Values {
    let mut result = Values::new();
    let op = a.op.to_string();
    if !matches!(op.as_str(), "sum" | "avg") {
        return result;
    }
    let mut counts = BTreeMap::<Labels, usize>::new();
    for (mut m, h) in values {
        grouped(&mut m, a);
        *counts.entry(m.clone()).or_default() += 1;
        result.entry(m).or_default().merge(h)
    }
    if op == "avg" {
        for (m, h) in &mut result {
            h.divide(counts[m] as f64)
        }
    }
    result
}

/// The series of one histogram stored a bucket each, by their `le` label.
mod classic {
    pub type Buckets = Vec<(f64, f64)>;

    /// Sorted, with one count per boundary; `None` without the +Inf bucket.
    fn tidy(mut buckets: Buckets) -> Option<Buckets> {
        buckets.sort_by(|a, b| a.0.total_cmp(&b.0));
        buckets.last().filter(|b| b.0 == f64::INFINITY)?;
        let mut out = Buckets::new();
        for (le, n) in buckets {
            match out.last_mut() {
                Some(last) if last.0 == le => last.1 += n,
                _ => out.push((le, n)),
            }
        }
        Some(out)
    }
    fn close(a: f64, b: f64) -> bool {
        let sum = a.abs() + b.abs();
        if a == 0. || b == 0. || sum < f64::MIN_POSITIVE {
            return (a - b).abs() < 1e-12 * f64::MIN_POSITIVE;
        }
        (a - b).abs() / sum.min(f64::MAX) < 1e-12
    }

    /// The quantile, and the lowest and highest bucket whose count was below the one before it with
    /// the largest such difference.
    pub fn quantile(q: f64, buckets: Buckets) -> (f64, Option<(f64, f64, f64)>) {
        if q.is_nan() {
            return (f64::NAN, None);
        }
        if q < 0. {
            return (f64::NEG_INFINITY, None);
        }
        if q > 1. {
            return (f64::INFINITY, None);
        }
        let Some(mut all) = tidy(buckets) else {
            return (f64::NAN, None);
        };
        let mut forced = None;
        let mut before = all[0].1;
        for (le, n) in &mut all[1..] {
            if *n == before {
                continue;
            }
            if close(before, *n) {
                *n = before;
            } else if *n < before {
                let (lo, _, most) = forced.unwrap_or((*le, *le, 0f64));
                forced = Some((lo, *le, most.max(before - *n)));
                *n = before;
            } else {
                before = *n;
            }
        }
        let total = all[all.len() - 1].1;
        if all.len() < 2 || total == 0. {
            return (f64::NAN, forced);
        }
        let rank = q * total;
        let finite = &all[..all.len() - 1];
        let at = finite.partition_point(|b| b.1 < rank || b.1.is_nan());
        let value = match at {
            at if at == finite.len() => finite[at - 1].0,
            0 if all[0].0 <= 0. => all[0].0,
            0 => all[0].0 * (rank / all[0].1),
            at => {
                let ((from, below), (to, n)) = (all[at - 1], all[at]);
                from + (to - from) * ((rank - below) / (n - below))
            }
        };
        (value, forced)
    }

    pub fn fraction(lower: f64, upper: f64, buckets: Buckets) -> f64 {
        let Some(all) = tidy(buckets) else {
            return f64::NAN;
        };
        let count = all[all.len() - 1].1;
        if count == 0. || lower.is_nan() || upper.is_nan() {
            return f64::NAN;
        }
        if lower >= upper {
            return 0.;
        }
        let below = |x: f64| {
            let mut rank = 0.;
            let mut from = if all[0].0 <= 0. {
                f64::NEG_INFINITY
            } else {
                0.
            };
            for &(to, n) in &all {
                if from >= x {
                    return rank;
                }
                if to > x {
                    return if from == f64::NEG_INFINITY {
                        n
                    } else {
                        rank + (n - rank) * (x - from) / (to - from)
                    };
                }
                (from, rank) = (to, n);
            }
            count
        };
        (below(upper).min(count) - below(lower).min(count)) / count
    }
}

impl Eval<'_> {
    pub(super) fn hist_function(&mut self, f: &parser::Call, t: i64) -> Result<Vector> {
        let args = &f.args.args;
        let op = f.func.name;
        let mut params = vec![];
        let (expr, scalars) = args.split_last().ok_or_else(invalid)?;
        for arg in scalars {
            params.push(self.scalar(arg, t)?)
        }
        let (floats, mut hists) = self.both(expr, t)?;
        let mut result = vec![];
        if op == "histogram_quantile" {
            self.check_quantile(params[0], &args[0]);
        }
        if matches!(op, "histogram_quantile" | "histogram_fraction") {
            let mut found = BTreeMap::<Labels, classic::Buckets>::new();
            for (mut m, x) in floats {
                let le = m.remove("le").unwrap_or_default();
                match params::float(&le).filter(|le| !le.is_nan()) {
                    Some(le) => found.entry(m).or_default().push((le, x)),
                    None => self.note(
                        format!(
                            "PromQL warning: bucket label \"le\" is missing or has a malformed value of {}",
                            params::quote(le.as_bytes())
                        ),
                        expr,
                    ),
                }
            }
            hists.retain(|m, _| {
                let twice = found.remove(m).is_some();
                if twice {
                    self.note(
                        "PromQL warning: vector contains a mix of classic and native histograms",
                        expr,
                    );
                }
                !twice
            });
            for (mut m, buckets) in found {
                m.remove("__name__");
                let x = if op == "histogram_quantile" {
                    let (x, forced) = classic::quantile(params[0], buckets);
                    if let Some(forced) = forced {
                        self.forced(forced, t, expr)
                    }
                    x
                } else {
                    classic::fraction(params[0], params[1], buckets)
                };
                result.push((m, x));
            }
        }
        for (mut m, h) in hists {
            m.remove("__name__");
            let x = match op {
                "histogram_count" => h.count,
                "histogram_sum" => h.total,
                "histogram_avg" => h.total / h.count,
                "histogram_quantile" => quantile(&h, params[0]),
                "histogram_fraction" => fraction(&h, params[0], params[1]),
                "histogram_stdvar" => spread(&h),
                "histogram_stddev" => spread(&h).sqrt(),
                _ => return Err(validation("unsupported histogram function")),
            };
            result.push((m, x));
        }
        Ok(result)
    }
}
