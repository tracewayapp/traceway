mod functions;
pub(super) mod hist;
mod rollup;
use super::*;

pub(super) fn points(
    db: &telemetry::Connection,
    id: &str,
    start: i64,
    end: i64,
    filters: &Query,
    metadata: bool,
) -> Result<Series> {
    let (table, start) = if metadata {
        rollup::discovery(start)
    } else {
        ("metric_points", start)
    };
    let select = if metadata {
        "DISTINCT name,tags,0,NULL"
    } else {
        "name,tags,value,recorded_at"
    };
    let suffix = if metadata {
        "LIMIT 100001"
    } else {
        "ORDER BY recorded_at LIMIT 5000001"
    };
    let mut statement = db.prepare(&format!(
        "SELECT {select} FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ? {suffix}"
    ))?;
    let mut rows = statement.query(telemetry::params![id, timestamp(start)?, timestamp(end)?])?;
    let mut series = Series::new();
    let mut n = 0;
    while let Some(row) = rows.next()? {
        n += 1;
        if n > 5_000_000 {
            return Err(validation("too many samples"));
        }
        let mut labels: Labels =
            serde_json::from_str(&row.get::<_, String>(1)?).map_err(internal)?;
        if filters.iter().any(|(k, v)| labels.get(k) != Some(v)) {
            continue;
        }
        labels.retain(|_, v| !v.is_empty());
        labels.insert("__name__".into(), row.get(0)?);
        if metadata {
            series.entry(labels).or_default();
        } else {
            let at = date(&display_date(row.get(3)?))?.timestamp_millis();
            series.entry(labels).or_default().push((at, row.get(2)?));
        }
    }
    Ok(series)
}

fn aggregate(op: &str, values: &[f64]) -> Result<f64> {
    let n = values.len() as f64;
    let sum = || values.iter().sum::<f64>();
    Ok(match op {
        "sum" => sum(),
        "count" => n,
        "avg" => sum() / n,
        "group" | "present" => 1.,
        "last" => values[values.len() - 1],
        "first" => values[0],
        "max" => values.iter().copied().fold(f64::NAN, f64::max),
        "min" => values.iter().copied().fold(f64::NAN, f64::min),
        "stdvar" | "stddev" => {
            let mean = sum() / n;
            let variance = values.iter().map(|x| (x - mean).powi(2)).sum::<f64>() / n;
            if op == "stddev" {
                variance.sqrt()
            } else {
                variance
            }
        }
        _ => return Err(validation(&format!("unsupported aggregation {op}"))),
    })
}

fn range_value(
    op: &str,
    points: &[(i64, f64)],
    end: i64,
    range: i64,
    log: bool,
    parameter: f64,
) -> Result<Option<f64>> {
    if points.is_empty() {
        return Ok(None);
    }
    if op == "rate" && log {
        return Ok(Some(
            points.iter().map(|p| p.1).sum::<f64>() * 1000. / range as f64,
        ));
    }
    if op == "quantile_over_time" {
        return Ok(Some(quantile(
            parameter,
            points.iter().map(|p| p.1).collect(),
        )));
    }
    if matches!(op, "deriv" | "predict_linear") {
        if points.len() < 2 {
            return Ok(None);
        }
        let n = points.len() as f64;
        let x = |t: i64| (t - end) as f64 / 1000.;
        let mx = points.iter().map(|p| x(p.0)).sum::<f64>() / n;
        let my = points.iter().map(|p| p.1).sum::<f64>() / n;
        let slope = points
            .iter()
            .map(|p| (x(p.0) - mx) * (p.1 - my))
            .sum::<f64>()
            / points.iter().map(|p| (x(p.0) - mx).powi(2)).sum::<f64>();
        return Ok(Some(if op == "deriv" {
            slope
        } else {
            my + slope * (parameter - mx)
        }));
    }
    if let Some(name) = op.strip_suffix("_over_time") {
        return aggregate(name, &points.iter().map(|p| p.1).collect::<Vec<_>>()).map(Some);
    }
    if op == "resets" || op == "changes" {
        return Ok(Some(
            points
                .windows(2)
                .filter(|p| {
                    if op == "resets" {
                        p[1].1 < p[0].1
                    } else {
                        p[1].1 != p[0].1
                    }
                })
                .count() as f64,
        ));
    }
    if !matches!(op, "rate" | "irate" | "increase" | "delta" | "idelta") {
        return Err(validation("unsupported range function"));
    }
    if points.len() < 2 {
        return Ok(None);
    }
    let instant = matches!(op, "irate" | "idelta");
    let points = if instant {
        &points[points.len() - 2..]
    } else {
        points
    };
    let (a, x) = points[0];
    let (b, y) = points[points.len() - 1];
    if a == b {
        return Ok(None);
    }
    let counter = matches!(op, "rate" | "irate" | "increase");
    let mut delta = y - x;
    if counter {
        for pair in points.windows(2) {
            if pair[0].1 > pair[1].1 {
                delta += pair[0].1;
            }
        }
    }
    let span = (b - a) as f64;
    if instant {
        return Ok(Some(if counter { delta * 1000. / span } else { delta }));
    }
    let mean = span / (points.len() - 1) as f64;
    // Prometheus extrapolates only half a sample interval across a long gap.
    let extend = |gap: f64| if gap >= mean * 1.1 { mean / 2. } else { gap };
    let mut before = extend((a - end + range) as f64);
    if counter && delta > 0. && x >= 0. {
        before = before.min(span * x / delta);
    }
    let after = extend((end - b) as f64);
    let factor = (span + before + after) / span;
    Ok(Some(
        delta * factor
            / if op == "rate" {
                range as f64 / 1000.
            } else {
                1.
            },
    ))
}

fn selector_labels(v: &VectorSelector, m: &Labels, exact: bool, log: bool) -> Option<Labels> {
    let mut labels = m.clone();
    if !log {
        for (name, value) in m {
            let esc = escaped(name);
            if !m.contains_key(&esc) && v.matchers.matchers.iter().any(|f| f.name == esc) {
                labels.insert(esc, value.clone());
            }
        }
        if !exact
            && let Some(name) = &v.name
            && escaped(&m["__name__"]) == *name
        {
            labels.insert("__name__".into(), name.clone());
        }
    }
    matches(v, &labels).then_some(labels)
}
struct Eval<'a> {
    histograms: &'a hist::Histograms,
    source: &'a Series,
    extrema: &'a BTreeMap<Labels, Vec<(f64, f64)>>,
    pick: &'static str,
    window: &'a Window,
    log: bool,
    remaining: usize,
    deadline: Instant,
}
impl Eval<'_> {
    fn select(&mut self, v: &VectorSelector, t: i64, range: i64, instant: bool) -> Result<Series> {
        let t = selector_time(v, self.window, t)?;
        if !v.matchers.or_matchers.is_empty() {
            return Err(validation("unsupported selector modifier"));
        }
        let mut result = Series::new();
        let exact = v
            .name
            .as_ref()
            .is_some_and(|s| self.source.keys().any(|m| m.get("__name__") == Some(s)));
        for (m, points) in self.source {
            let Some(labels) = selector_labels(v, m, exact, self.log) else {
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
            let mut samples = points[lo..hi].to_vec();
            if matches!(self.pick, "min_over_time" | "max_over_time")
                && let Some(limits) = self.extrema.get(m)
            {
                for (p, &(min, max)) in samples.iter_mut().zip(&limits[lo..hi]) {
                    p.1 = if self.pick == "min_over_time" {
                        min
                    } else {
                        max
                    }
                }
            }
            result.insert(labels, samples);
            if result.len() > 10000 {
                return Err(validation("too many series"));
            }
        }
        Ok(result)
    }
    fn instant(&mut self, v: &VectorSelector, t: i64, as_time: bool) -> Result<Vector> {
        Ok(self
            .select(v, t, self.window.lookback, true)?
            .into_iter()
            .map(|(mut labels, p)| {
                let value = if as_time {
                    labels.remove("__name__");
                    p[0].0 as f64 / 1000.
                } else {
                    p[0].1
                };
                (labels, value)
            })
            .collect())
    }

    fn matrix(&mut self, e: &Expr, t: i64) -> Result<(Series, i64, i64)> {
        match e {
            Expr::MatrixSelector(r) => {
                let width = r.range.as_millis() as i64;
                let end = selector_time(&r.vs, self.window, t)?;
                Ok((self.select(&r.vs, t, width, false)?, end, width))
            }
            Expr::Subquery(s) => {
                let end = modified_time(&s.at, &s.offset, self.window, t)?;
                let width = s.range.as_millis() as i64;
                let step = s.step.unwrap_or(Duration::from_secs(60)).as_millis() as i64;
                if step < 1 || width / step > 10000000 {
                    return Err(validation("too many query samples"));
                }
                let start = (end - width)
                    .div_euclid(step)
                    .checked_add(1)
                    .and_then(|v| v.checked_mul(step))
                    .ok_or_else(invalid)?;
                let mut series = Series::new();
                for at in (start..=end).step_by(step as usize) {
                    let vector = self.eval(&s.expr, at)?;
                    self.remaining = self
                        .remaining
                        .checked_sub(vector.len().max(1))
                        .ok_or(validation("too many query samples"))?;
                    for (labels, v) in vector {
                        series.entry(labels).or_default().push((at, v));
                    }
                }
                Ok((series, end, width))
            }
            Expr::Extension(_) => {
                let mode = modifiers::extended(e).ok_or_else(invalid)?;
                let op = self.pick;
                if !matches!(op, "" | "rate" | "increase" | "delta")
                    && (mode.smooth || !matches!(op, "changes" | "resets"))
                {
                    return Err(validation("invalid range function for extended selector"));
                }
                let sel = &mode.selector;
                let width = sel.range.as_millis() as i64;
                let end = selector_time(&sel.vs, self.window, t)?;
                let extra = if mode.smooth { self.window.lookback } else { 0 };
                let mut v = sel.vs.clone();
                v.at = None;
                v.offset = None;
                let mut series =
                    self.select(&v, end + extra, width + self.window.lookback + extra, false)?;
                series.retain(|_, values| {
                    *values = modifiers::boundaries(values, end - width, end, mode.smooth, op);
                    !values.is_empty()
                });
                Ok((series, end, width))
            }
            Expr::Paren(p) => self.matrix(&p.expr, t),
            _ => Err(validation("expected range vector")),
        }
    }

    fn eval(&mut self, e: &Expr, t: i64) -> Result<Vector> {
        if Instant::now() > self.deadline {
            return Err(err(503, "query timed out"));
        }
        match e {
            Expr::NumberLiteral(n) => Ok(vec![(Labels::new(), n.val)]),
            Expr::Paren(p) => self.eval(&p.expr, t),
            Expr::Unary(u) => Ok(self
                .eval(&u.expr, t)?
                .into_iter()
                .map(|(mut m, x)| {
                    m.remove("__name__");
                    (m, -x)
                })
                .collect()),
            Expr::VectorSelector(v) => self.instant(v, t, false),
            Expr::Aggregate(a) => self.group(a, t),
            Expr::Call(f) => self.function(f, t),
            Expr::Binary(b) => binary::combine(b, self.eval(&b.lhs, t)?, self.eval(&b.rhs, t)?),
            _ => Err(validation("unsupported expression type")),
        }
    }
}

fn selector_time(v: &VectorSelector, w: &Window, t: i64) -> Result<i64> {
    modified_time(&v.at, &v.offset, w, t)
}
fn modified_time(
    at: &Option<parser::AtModifier>,
    offset: &Option<parser::Offset>,
    w: &Window,
    t: i64,
) -> Result<i64> {
    let anchor = match at {
        Some(parser::AtModifier::Start) => w.start,
        Some(parser::AtModifier::End) => w.end,
        Some(parser::AtModifier::At(at)) => {
            let value = at
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_millis() as i128)
                .unwrap_or_else(|e| -(e.duration().as_millis() as i128));
            i64::try_from(value).map_err(|_| invalid())?
        }
        None => t,
    };
    let shift = match offset {
        Some(parser::Offset::Pos(d)) => -(d.as_millis() as i128),
        Some(parser::Offset::Neg(d)) => d.as_millis() as i128,
        None => 0,
    };
    i64::try_from(anchor as i128 + shift)
        .ok()
        .filter(|x| DateTime::from_timestamp_millis(*x).is_some())
        .ok_or(validation("invalid selector time"))
}

fn plan(e: &Expr, w: &Window, bounds: &mut Option<(i64, i64)>) -> Result<()> {
    let mut extend = |v: &VectorSelector, range: i64| -> Result<()> {
        let start = selector_time(v, w, w.start)?
            .checked_sub(range)
            .ok_or_else(invalid)?;
        let end = selector_time(v, w, w.end)?;
        *bounds = Some(bounds.map_or((start, end), |(a, b)| (a.min(start), b.max(end))));
        Ok(())
    };
    match e {
        Expr::Subquery(s) => {
            let range = i64::try_from(s.range.as_millis())
                .ok()
                .filter(|n| *n <= 63158400000)
                .ok_or(validation("range too long"))?;
            let inner = Window {
                instant: w.instant,
                lookback: w.lookback,
                timeout: w.timeout,
                start: modified_time(&s.at, &s.offset, w, w.start)? - range,
                end: modified_time(&s.at, &s.offset, w, w.end)?,
                step: w.step,
            };
            plan(&s.expr, &inner, bounds)?;
        }
        Expr::Extension(_) => {
            let m = modifiers::extended(e).ok_or_else(invalid)?;
            let width = i64::try_from(m.selector.range.as_millis())
                .ok()
                .filter(|n| *n <= 63158400000)
                .ok_or(validation("range too long"))?;
            extend(&m.selector.vs, width + w.lookback)?;
            if m.smooth
                && let Some((_, end)) = bounds
            {
                *end = (*end).max(selector_time(&m.selector.vs, w, w.end)? + w.lookback);
            }
        }
        Expr::MatrixSelector(r) => extend(
            &r.vs,
            i64::try_from(r.range.as_millis())
                .ok()
                .filter(|n| *n <= 63158400000)
                .ok_or(validation("range too long"))?,
        )?,
        Expr::VectorSelector(v) => extend(v, w.lookback)?,
        Expr::Aggregate(a) => {
            plan(&a.expr, w, bounds)?;
            if let Some(p) = &a.param {
                plan(p, w, bounds)?
            }
        }
        Expr::Call(f) => {
            for a in &f.args.args {
                plan(a, w, bounds)?
            }
        }
        Expr::Binary(b) => {
            plan(&b.lhs, w, bounds)?;
            plan(&b.rhs, w, bounds)?
        }
        Expr::Unary(u) => plan(&u.expr, w, bounds)?,
        Expr::Paren(p) => plan(&p.expr, w, bounds)?,
        _ => {}
    }
    Ok(())
}

fn quantile(q: f64, mut values: Vec<f64>) -> f64 {
    if q.is_nan() || values.is_empty() {
        return f64::NAN;
    }
    if q < 0. {
        return f64::NEG_INFINITY;
    }
    if q > 1. {
        return f64::INFINITY;
    }
    values.sort_by(f64::total_cmp);
    let pos = q * (values.len() - 1) as f64;
    let f = pos.fract();
    values[pos.floor() as usize] * (1. - f) + values[pos.ceil() as usize] * f
}
pub(super) fn evaluate(
    db: &telemetry::Connection,
    id: &str,
    e: &Expr,
    logs: Option<Series>,
    w: &Window,
    filters: &Query,
    registry: &Registry,
) -> Result<(Series, hist::Histograms, Option<String>)> {
    let mut adjusted = w.clone();
    let (resolution, note) = if logs.is_none() {
        rollup::resolution(e, &mut adjusted)?
    } else {
        (0, None)
    };
    let w = &adjusted;
    let mut extrema = BTreeMap::new();
    let mut histograms = hist::Histograms::new();
    let deadline = Instant::now() + w.timeout;
    let log = logs.is_some();
    let source = match logs {
        Some(lines) => lines,
        None => {
            let mut bounds = None;
            plan(e, w, &mut bounds)?;
            match bounds {
                None => Series::new(),
                Some((start, end)) => {
                    histograms = hist::load(db, id, start, end, filters, false)?;
                    let mut data = if resolution > 0 {
                        let rolled = rollup::Rolled::load(
                            db, id, start, end, filters, resolution, registry,
                        )?;
                        extrema = rolled.extrema;
                        rolled.values
                    } else {
                        points(db, id, start, end, filters, false)?
                    };
                    if !histograms.is_empty() {
                        let names = histograms
                            .keys()
                            .map(|m| &m["__name__"])
                            .collect::<BTreeSet<_>>();
                        data.retain(|m, _| !names.contains(&m["__name__"]));
                    }
                    data
                }
            }
        }
    };
    let mut engine = Eval {
        histograms: &histograms,
        source: &source,
        extrema: &extrema,
        pick: "",
        window: w,
        log,
        remaining: 10000000,
        deadline,
    };
    if e.value_type() == parser::value::ValueType::Matrix {
        let h = if let Expr::MatrixSelector(r) = e {
            engine.hist_select(&r.vs, w.end, r.range.as_millis() as i64, false)?
        } else {
            hist::Histograms::new()
        };
        return Ok((engine.matrix(e, w.end)?.0, h, note));
    }
    let mut result = Series::new();
    let mut hist_result = hist::Histograms::new();
    for t in (w.start..=w.end).step_by(w.step as usize) {
        if Instant::now() > deadline {
            return Err(err(503, "query timed out"));
        }
        for (m, h) in engine.hist_eval(e, t)? {
            hist_result.entry(m).or_default().push((t, h));
        }
        for (m, x) in engine.eval(e, t)? {
            result.entry(m).or_default().push((t, x));
        }
    }
    Ok((result, hist_result, note))
}
