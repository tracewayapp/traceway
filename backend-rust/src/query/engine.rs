mod functions;
pub(super) mod hist;
mod rollup;
pub(super) mod store;
use super::*;
use std::cell::RefCell;

thread_local! {
    /// Metrics without a counter suffix that `rate` or `increase` read samples of, for
    /// Prometheus' info annotation.
    pub(super) static NON_COUNTERS: RefCell<Vec<String>> = const { RefCell::new(Vec::new()) };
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

fn pick(function: &str) -> &'static str {
    match function {
        "min_over_time" => "min",
        "max_over_time" => "max",
        _ => "",
    }
}
fn slice(points: &[(i64, f64)], t: i64, range: i64, instant: bool) -> &[(i64, f64)] {
    let lo = points.partition_point(|p| p.0 <= t - range);
    let hi = points.partition_point(|p| p.0 <= t);
    if hi <= lo {
        return &[];
    }
    &points[if instant { hi - 1 } else { lo }..hi]
}
struct Eval<'a> {
    store: Option<&'a store::Store<'a>>,
    source: &'a Series,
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
        let mut take = |labels: &Labels, points: &[(i64, f64)], remaining: &mut usize| {
            let samples = slice(points, t, range, instant);
            if samples.is_empty() {
                return Ok(());
            }
            *remaining = remaining
                .checked_sub(samples.len())
                .ok_or(validation("too many query samples"))?;
            result.insert(labels.clone(), samples.to_vec());
            if !self.log && result.len() > 10000 {
                return Err(validation("too many series"));
            }
            Ok(())
        };
        if let Some(store) = self.store {
            let data = store.select(&store::matchers(v), pick(self.pick))?;
            for (labels, points) in &data.floats {
                take(labels, points, &mut self.remaining)?;
            }
        } else {
            for (m, points) in self.source {
                if matches(v, m) {
                    take(m, points, &mut self.remaining)?;
                }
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
            Expr::Paren(_) | Expr::Unary(_) | Expr::Aggregate(_) | Expr::Binary(_) => {
                Ok(self.both(e, t)?.0)
            }
            Expr::VectorSelector(v) => self.instant(v, t, false),
            Expr::Call(f) => {
                let saved = std::mem::replace(&mut self.pick, f.func.name);
                let result = self.function(f, t);
                self.pick = saved;
                result
            }
            _ => Err(validation("unsupported expression type")),
        }
    }

    /// The numbers and the histograms of an expression. An operator reads its operands once for both.
    fn both(&mut self, e: &Expr, t: i64) -> Result<(Vector, hist::Values)> {
        use binary::Cell;
        match bare(e) {
            Expr::Unary(u) => {
                let (floats, hists) = self.both(&u.expr, t)?;
                let unnamed = |mut m: Labels| {
                    m.remove("__name__");
                    m
                };
                let floats = floats.into_iter().map(|(m, x)| (unnamed(m), -x));
                let hists = hists.into_iter().map(|(m, mut h)| {
                    h.scale(-1.);
                    (unnamed(m), h)
                });
                Ok((floats.collect(), hists.collect()))
            }
            Expr::Aggregate(a) => self.unpicked(|e| {
                let (floats, hists) = e.both(&a.expr, t)?;
                Ok((e.group(a, floats, &hists, t)?, hist::group(a, hists)))
            }),
            Expr::Binary(b) => self.unpicked(|e| {
                let mut side = |e_: &Expr| -> Result<binary::Cells> {
                    let (floats, hists) = e.both(e_, t)?;
                    let floats = floats.into_iter().map(|(m, x)| (m, Cell::Float(x)));
                    let hists = hists.into_iter().map(|(m, h)| (m, Cell::Hist(h.into())));
                    Ok(floats.chain(hists).collect())
                };
                let (lhs, rhs) = (side(&b.lhs)?, side(&b.rhs)?);
                let (mut floats, mut hists) = (vec![], hist::Values::new());
                for (m, cell) in binary::combine(b, lhs, rhs)? {
                    match cell {
                        Cell::Float(x) => floats.push((m, x)),
                        Cell::Hist(h) => drop(hists.insert(m, *h)),
                    }
                }
                Ok((floats, hists))
            }),
            e => Ok((self.eval(e, t)?, self.hist_eval(e, t)?)),
        }
    }
}

fn bare(mut e: &Expr) -> &Expr {
    while let Expr::Paren(p) = e {
        e = &p.expr
    }
    e
}
/// Leaves the labels an aggregation groups by.
fn grouped(labels: &mut Labels, a: &parser::AggregateExpr) {
    labels.retain(|k, _| match &a.modifier {
        None => false,
        Some(LabelModifier::Include(keys)) => keys.labels.contains(k),
        Some(LabelModifier::Exclude(keys)) => k != "__name__" && !keys.labels.contains(k),
    })
}

impl Eval<'_> {
    /// A rollup bucket stands for its minimum or maximum only for a selector whose
    /// nearest enclosing function is min_over_time or max_over_time.
    fn unpicked<T>(&mut self, f: impl FnOnce(&mut Self) -> Result<T>) -> Result<T> {
        let saved = std::mem::take(&mut self.pick);
        let result = f(self);
        self.pick = saved;
        result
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

/// The range of samples an expression reads when it is evaluated from `start` to `end`. Wherever they
/// stand, `@ start()` and `@ end()` are those of the window.
fn plan(
    e: &Expr,
    w: &Window,
    (start, end): (i64, i64),
    bounds: &mut Option<(i64, i64)>,
) -> Result<()> {
    let within = (start, end);
    let mut extend = |v: &VectorSelector, range: i64| -> Result<()> {
        let start = selector_time(v, w, start)?
            .checked_sub(range)
            .ok_or_else(invalid)?;
        let end = selector_time(v, w, end)?;
        *bounds = Some(bounds.map_or((start, end), |(a, b)| (a.min(start), b.max(end))));
        Ok(())
    };
    match e {
        Expr::Subquery(s) => {
            let range = i64::try_from(s.range.as_millis())
                .ok()
                .filter(|n| *n <= 63158400000)
                .ok_or(validation("range too long"))?;
            let inner = (
                modified_time(&s.at, &s.offset, w, start)? - range,
                modified_time(&s.at, &s.offset, w, end)?,
            );
            plan(&s.expr, w, inner, bounds)?;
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
                *end = (*end).max(selector_time(&m.selector.vs, w, within.1)? + w.lookback);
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
            plan(&a.expr, w, within, bounds)?;
            if let Some(p) = &a.param {
                plan(p, w, within, bounds)?
            }
        }
        Expr::Call(f) => {
            for a in &f.args.args {
                plan(a, w, within, bounds)?
            }
        }
        Expr::Binary(b) => {
            plan(&b.lhs, w, within, bounds)?;
            plan(&b.rhs, w, within, bounds)?
        }
        Expr::Unary(u) => plan(&u.expr, w, within, bounds)?,
        Expr::Paren(p) => plan(&p.expr, w, within, bounds)?,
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
/// max_over_time((-e)[r:s]) is -min_over_time(e[r:s]), so its selectors read rollup
/// minimums rather than the negated maximums.
pub(super) fn rewrite_negated_extremes(e: Expr) -> Expr {
    let boxed = |e: Box<Expr>| Box::new(rewrite_negated_extremes(*e));
    match e {
        Expr::Aggregate(mut a) => {
            a.expr = boxed(a.expr);
            a.param = a.param.map(boxed);
            Expr::Aggregate(a)
        }
        Expr::Binary(mut b) => {
            b.lhs = boxed(b.lhs);
            b.rhs = boxed(b.rhs);
            Expr::Binary(b)
        }
        Expr::Paren(mut p) => {
            p.expr = boxed(p.expr);
            Expr::Paren(p)
        }
        Expr::Unary(mut u) => {
            u.expr = boxed(u.expr);
            Expr::Unary(u)
        }
        Expr::Subquery(mut q) => {
            q.expr = boxed(q.expr);
            Expr::Subquery(q)
        }
        Expr::Call(mut f) => {
            f.args.args = f.args.args.into_iter().map(boxed).collect();
            let opposite = match f.func.name {
                "max_over_time" => "min_over_time",
                "min_over_time" => "max_over_time",
                _ => return Expr::Call(f),
            };
            if f.args.args.len() != 1 {
                return Expr::Call(f);
            }
            let Expr::Subquery(q) = &mut *f.args.args[0] else {
                return Expr::Call(f);
            };
            let mut inner = &*q.expr;
            while let Expr::Paren(p) = inner {
                inner = &p.expr
            }
            let Expr::Unary(u) = inner else {
                return Expr::Call(f);
            };
            q.expr = u.expr.clone();
            f.func.name = opposite;
            Expr::Unary(parser::UnaryExpr {
                expr: Box::new(rewrite_negated_extremes(Expr::Call(f))),
            })
        }
        e => e,
    }
}

fn inject(e: &mut Expr, filters: &[promql_parser::label::Matcher]) {
    match e {
        Expr::VectorSelector(v) => v.matchers.matchers.extend(filters.iter().cloned()),
        Expr::MatrixSelector(m) => m.vs.matchers.matchers.extend(filters.iter().cloned()),
        Expr::Extension(_) => {
            if let Some(m) = modifiers::extended(e) {
                let mut m = m.clone();
                m.selector
                    .vs
                    .matchers
                    .matchers
                    .extend(filters.iter().cloned());
                *e = Expr::Extension(parser::Extension {
                    expr: std::sync::Arc::new(m),
                });
            }
        }
        Expr::Aggregate(a) => {
            inject(&mut a.expr, filters);
            if let Some(p) = &mut a.param {
                inject(p, filters)
            }
        }
        Expr::Call(f) => {
            for a in &mut f.args.args {
                inject(a, filters)
            }
        }
        Expr::Binary(b) => {
            inject(&mut b.lhs, filters);
            inject(&mut b.rhs, filters)
        }
        Expr::Subquery(q) => inject(&mut q.expr, filters),
        Expr::Unary(u) => inject(&mut u.expr, filters),
        Expr::Paren(p) => inject(&mut p.expr, filters),
        _ => {}
    }
}

pub(super) fn evaluate(
    db: &telemetry::Connection,
    id: &str,
    e: &Expr,
    logs: Option<Series>,
    w: &Window,
    filters: &Query,
    registry: &Registry,
) -> Result<(Series, hist::Histograms, Vec<String>)> {
    let mut adjusted = w.clone();
    let log = logs.is_some();
    let rewritten;
    let e = if log {
        e
    } else {
        if filters.contains_key("__name__") {
            return Err(err(400, "a tag filter cannot be named __name__"));
        }
        let mut copy = e.clone();
        inject(
            &mut copy,
            &filters
                .iter()
                .map(|(k, v)| {
                    promql_parser::label::Matcher::new(promql_parser::label::MatchOp::Equal, k, v)
                })
                .collect::<Vec<_>>(),
        );
        rewritten = rewrite_negated_extremes(copy);
        &rewritten
    };
    let (resolution, note) = if log {
        (0, None)
    } else {
        rollup::resolution(e, &mut adjusted)?
    };
    let w = &adjusted;
    let deadline = Instant::now() + w.timeout;
    let source = logs.unwrap_or_default();
    let mut bounds = None;
    if !log {
        plan(e, w, (w.start, w.end), &mut bounds)?;
    }
    let store = match bounds {
        Some((start, end)) => Some(store::Store::new(
            db,
            id,
            start,
            end,
            resolution,
            registry,
            store::Names::of(e),
            false,
        )?),
        None => None,
    };
    let mut engine = Eval {
        store: store.as_ref(),
        source: &source,
        pick: "",
        window: w,
        log,
        remaining: 10000000,
        deadline,
    };
    let notes = || {
        let read = store.iter().flat_map(|s| s.warnings.borrow().clone());
        note.iter().cloned().chain(read).collect()
    };
    if e.value_type() == parser::value::ValueType::Matrix {
        let h = if let Expr::MatrixSelector(r) = bare(e) {
            engine.hist_select(&r.vs, w.end, r.range.as_millis() as i64, false)?
        } else {
            hist::Histograms::new()
        };
        let data = engine.matrix(e, w.end)?.0;
        return Ok((data, h, notes()));
    }
    let mut result = Series::new();
    let mut hist_result = hist::Histograms::new();
    for t in (w.start..=w.end).step_by(w.step as usize) {
        if Instant::now() > deadline {
            return Err(err(503, "query timed out"));
        }
        let (floats, hists) = engine.both(e, t)?;
        for (m, h) in hists {
            hist_result.entry(m).or_default().push((t, h));
        }
        for (m, x) in floats {
            result.entry(m).or_default().push((t, x));
        }
    }
    Ok((result, hist_result, notes()))
}
