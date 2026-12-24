mod functions;
pub(super) mod hist;
mod rollup;
pub(super) mod store;
use super::*;

/// What the engine tells about a query besides its result.
#[derive(Default)]
pub(super) struct Notes {
    /// The expression that was evaluated.
    expr: Option<Box<Expr>>,
    read: Vec<String>,
    /// Prometheus' annotations, each with the node of `expr` it is about.
    found: BTreeSet<(String, usize)>,
    forced: Option<Forced>,
}
/// Classic histograms whose bucket counts `histogram_quantile` had to correct.
struct Forced {
    node: usize,
    first: i64,
    last: i64,
    lowest: f64,
    highest: f64,
    most: f64,
    count: usize,
}
impl Notes {
    /// The warnings and the infos of the query as sent. Prometheus finds a node in the query as it
    /// prints it, then counts the line and column in the text it was given.
    pub fn texts(&self, query: &str) -> (Vec<String>, Vec<String>) {
        let mut warnings = self.read.clone();
        let mut infos = vec![];
        let Some(expr) = &self.expr else {
            return (warnings, infos);
        };
        if self.found.is_empty() && self.forced.is_none() {
            return (warnings, infos);
        }
        let mut starts = vec![];
        pretty::Printer::new(expr, query).starts(expr, 0, &mut starts);
        let place = |node: usize| starts.iter().rposition(|s| s.0 == node);
        let position = |order: Option<usize>| {
            let start = order.map_or(0, |i| starts[i].1);
            let Some(before) = query.as_bytes().get(..start) else {
                return "invalid position".to_owned();
            };
            let line = before.iter().filter(|b| **b == b'\n').count() + 1;
            let column = match before.iter().rposition(|b| *b == b'\n') {
                Some(i) => start - i,
                None => start + 1,
            };
            format!("{line}:{column}")
        };
        // The same text about several nodes is told once, about the last one evaluated.
        let mut last = BTreeMap::new();
        for (text, node) in &self.found {
            let at = last.entry(text).or_insert(None);
            *at = place(*node).max(*at)
        }
        let mut notes: Vec<_> = last
            .into_iter()
            .map(|(text, at)| format!("{text} ({})", position(at)))
            .collect();
        if let Some(f) = &self.forced {
            let time = |t: i64| {
                DateTime::from_timestamp_millis(t)
                    .unwrap_or_default()
                    .to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
            };
            notes.push(format!(
                "PromQL info: input to histogram_quantile needed to be fixed for monotonicity (see https://prometheus.io/docs/prometheus/latest/querying/functions/#histogram_quantile), from buckets {} to {}, with a max diff of {}, over {} samples from {} to {} ({})",
                crate::ingest::float_text(f.lowest),
                crate::ingest::float_text(f.highest),
                two_digits(f.most),
                f.count,
                time(f.first),
                time(f.last),
                position(place(f.node))
            ));
        }
        let (told, warned): (Vec<_>, Vec<_>) = notes
            .into_iter()
            .partition(|text| text.starts_with("PromQL info"));
        for (mut found, kind, out) in [
            (warned, "warning", &mut warnings),
            (told, "info", &mut infos),
        ] {
            let more = found.len().saturating_sub(10);
            found.truncate(10);
            out.append(&mut found);
            if more > 0 {
                out.push(format!("{more} more {kind} annotations omitted"))
            }
        }
        (warnings, infos)
    }
}
/// Go's %.2g.
fn two_digits(x: f64) -> String {
    let rounded: f64 = format!("{x:.1e}").parse().unwrap_or(x);
    if rounded != 0. && !(1e-4..100.).contains(&rounded.abs()) {
        let text = format!("{rounded:e}");
        let (digits, exp) = text.split_once('e').unwrap_or((&text, "0"));
        let exp: i32 = exp.parse().unwrap_or_default();
        let sign = if exp < 0 { '-' } else { '+' };
        return format!("{digits}e{sign}{:02}", exp.abs());
    }
    rounded.to_string()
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
                        p[1].1 != p[0].1 && !(p[1].1.is_nan() && p[0].1.is_nan())
                    }
                })
                .count() as f64,
        ));
    }
    if !matches!(op, "rate" | "irate" | "increase" | "delta" | "idelta") {
        return Err(validation("unsupported range function"));
    }
    let Some((factor, per)) = growth(op, points, end, range) else {
        return Ok(None);
    };
    let (_, last) = points[points.len() - 1];
    let from = if matches!(op, "irate" | "idelta") {
        points.len() - 2
    } else {
        0
    };
    let mut delta = last - points[from].1;
    if matches!(op, "rate" | "irate" | "increase") {
        for pair in points[from..].windows(2) {
            if pair[0].1 > pair[1].1 {
                delta += pair[0].1;
            }
        }
    }
    Ok(Some(delta * factor / per))
}
/// What to multiply and to divide the growth of a series by: a rate covers the whole range, also
/// where it has no samples. `None` without two samples to compare.
fn growth(op: &str, points: &[(i64, f64)], end: i64, range: i64) -> Option<(f64, f64)> {
    let instant = matches!(op, "irate" | "idelta");
    let points = if instant {
        points.get(points.len().checked_sub(2)?..)?
    } else {
        points
    };
    let ((a, x), (b, y)) = (*points.first()?, *points.last()?);
    if a == b {
        return None;
    }
    let span = (b - a) as f64 / 1000.;
    if instant {
        return Some((1., if op == "irate" { span } else { 1. }));
    }
    let mean = span / (points.len() - 1) as f64;
    // Prometheus extrapolates only half a sample interval across a long gap.
    let extend = |gap: f64| if gap >= mean * 1.1 { mean / 2. } else { gap };
    let mut before = extend((a - end + range) as f64 / 1000.);
    if op != "delta" && x >= 0. {
        let resets = points.windows(2).filter(|p| p[0].1 > p[1].1);
        let delta = y - x + resets.map(|p| p[0].1).sum::<f64>();
        if delta > 0. {
            before = before.min(span * (x / delta));
        }
    }
    let after = extend((end - b) as f64 / 1000.);
    let factor = (span + before + after) / span;
    Some((
        if op == "rate" {
            factor / (range as f64 / 1000.)
        } else {
            factor
        },
        1.,
    ))
}

fn pick(function: &str) -> &'static str {
    match function {
        "min_over_time" => "min",
        "max_over_time" => "max",
        _ => "",
    }
}
fn take<T: Clone>(
    remaining: &mut usize,
    points: &[(i64, T)],
    span: (i64, i64, bool),
) -> Result<Vec<(i64, T)>> {
    let samples = slice(points, span);
    *remaining = remaining
        .checked_sub(samples.len())
        .ok_or(validation("too many query samples"))?;
    Ok(samples.to_vec())
}
fn slice<T>(points: &[(i64, T)], (t, range, instant): (i64, i64, bool)) -> &[(i64, T)] {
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
    notes: Notes,
    /// A selector names no metric, so dropping the names can make two series one.
    unnamed: bool,
}
type Both = (Vector, hist::Values);
/// The samples of a range vector, and the end and width of its range.
struct Ranges {
    floats: Series,
    hists: hist::Histograms,
    end: i64,
    width: i64,
}
impl Eval<'_> {
    fn note(&mut self, text: impl Into<String>, about: &Expr) {
        let node = match bare(about) {
            // Prometheus places what it says about the series of a subquery at the query's start.
            Expr::Subquery(_) => 0,
            e => pretty::key(e),
        };
        self.notes.found.insert((text.into(), node));
    }
    fn check_quantile(&mut self, q: f64, about: &Expr) {
        if !(0. ..=1.).contains(&q) {
            let q = crate::ingest::float_text(q);
            self.note(
                format!("PromQL warning: quantile value should be between 0 and 1, got {q}"),
                about,
            )
        }
    }
    fn forced(&mut self, (lowest, highest, most): (f64, f64, f64), t: i64, about: &Expr) {
        let seen = self.notes.forced.get_or_insert(Forced {
            node: pretty::key(bare(about)),
            first: t,
            last: t,
            lowest,
            highest,
            most,
            count: 0,
        });
        seen.first = seen.first.min(t);
        seen.last = seen.last.max(t);
        seen.lowest = seen.lowest.min(lowest);
        seen.highest = seen.highest.max(highest);
        seen.most = seen.most.max(most);
        seen.count += 1;
    }
    fn select(
        &mut self,
        v: &VectorSelector,
        t: i64,
        range: i64,
        instant: bool,
    ) -> Result<(Series, hist::Histograms)> {
        let t = selector_time(v, self.window, t)?;
        if !v.matchers.or_matchers.is_empty() {
            return Err(validation("unsupported selector modifier"));
        }
        self.unnamed |= v.name.is_none() && !self.log;
        let span = (t, range, instant);
        let (mut floats, mut hists) = (Series::new(), hist::Histograms::new());
        let log = self.log;
        let mut add = |labels: &Labels, points: Vec<(i64, f64)>| {
            if !points.is_empty() {
                floats.insert(labels.clone(), points);
            }
            if !log && floats.len() > 10000 {
                return Err(validation("too many series"));
            }
            Ok(())
        };
        if let Some(store) = self.store {
            let data = store.select(&store::matchers(v), pick(self.pick))?;
            for (labels, points) in &data.floats {
                add(labels, take(&mut self.remaining, points, span)?)?;
            }
            for (labels, points) in &data.hists {
                let points = take(&mut self.remaining, points, span)?;
                if !points.is_empty() {
                    hists.insert(labels.clone(), points);
                }
                if hists.len() > 10000 {
                    return Err(validation("too many series"));
                }
            }
        } else {
            for (labels, points) in self.source {
                if matches(v, labels) {
                    add(labels, take(&mut self.remaining, points, span)?)?;
                }
            }
        }
        Ok((floats, hists))
    }
    fn matrix(&mut self, e: &Expr, t: i64) -> Result<Ranges> {
        match e {
            Expr::MatrixSelector(r) => {
                let width = r.range.as_millis() as i64;
                let end = selector_time(&r.vs, self.window, t)?;
                let (floats, hists) = self.select(&r.vs, t, width, false)?;
                Ok(Ranges {
                    floats,
                    hists,
                    end,
                    width,
                })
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
                let (mut floats, mut hists) = (Series::new(), hist::Histograms::new());
                for at in (start..=end).step_by(step as usize) {
                    let (numbers, histograms) = self.both(&s.expr, at)?;
                    self.remaining = self
                        .remaining
                        .checked_sub((numbers.len() + histograms.len()).max(1))
                        .ok_or(validation("too many query samples"))?;
                    for (labels, v) in numbers {
                        floats.entry(labels).or_default().push((at, v));
                    }
                    for (labels, h) in histograms {
                        hists.entry(labels).or_default().push((at, h));
                    }
                }
                Ok(Ranges {
                    floats,
                    hists,
                    end,
                    width,
                })
            }
            Expr::Extension(_) => {
                let mode = modifiers::extended(e).ok_or_else(invalid)?;
                let op = self.pick;
                if !matches!(op, "" | "rate" | "increase" | "delta")
                    && (mode.smooth || !matches!(op, "changes" | "resets"))
                {
                    return Err(validation(&format!(
                        "{} - not with {op}",
                        if mode.smooth {
                            "smoothed modifier can only be used with: delta, increase, rate"
                        } else {
                            "anchored modifier can only be used with: changes, delta, increase, rate, resets"
                        }
                    )));
                }
                let sel = &mode.selector;
                let width = sel.range.as_millis() as i64;
                let end = selector_time(&sel.vs, self.window, t)?;
                let extra = if mode.smooth { self.window.lookback } else { 0 };
                let mut v = sel.vs.clone();
                v.at = None;
                v.offset = None;
                let (mut floats, mut hists) =
                    self.select(&v, end + extra, width + self.window.lookback + extra, false)?;
                floats.retain(|_, values| {
                    *values = modifiers::boundaries(values, end - width, end, mode.smooth, op);
                    !values.is_empty()
                });
                if !hists.is_empty() && op.is_empty() {
                    return Err(validation(&format!(
                        "{} modifier is not supported with histograms",
                        if mode.smooth { "smoothed" } else { "anchored" }
                    )));
                }
                hists.retain(|_, values| {
                    *values = hist::boundaries(values, end - width, end, mode.smooth, op);
                    !values.is_empty()
                });
                Ok(Ranges {
                    floats,
                    hists,
                    end,
                    width,
                })
            }
            Expr::Paren(p) => self.matrix(&p.expr, t),
            _ => Err(validation("expected range vector")),
        }
    }

    fn eval(&mut self, e: &Expr, t: i64) -> Result<Vector> {
        Ok(self.both(e, t)?.0)
    }

    /// The numbers and the histograms of an expression. An operator reads its operands once for both.
    fn both(&mut self, e: &Expr, t: i64) -> Result<Both> {
        if Instant::now() > self.deadline {
            return Err(err(503, "query timed out"));
        }
        let e = bare(e);
        let result = self.evaluate(e, t)?;
        if self.unnamed && !matches!(e, Expr::VectorSelector(_)) {
            let mut seen = BTreeSet::new();
            if !result.0.iter().all(|(m, _)| seen.insert(m)) {
                return Err(validation(
                    "vector cannot contain metrics with the same labelset",
                ));
            }
        }
        Ok(result)
    }
    fn evaluate(&mut self, e: &Expr, t: i64) -> Result<Both> {
        use binary::Cell;
        match e {
            Expr::NumberLiteral(n) => Ok((vec![(Labels::new(), n.val)], hist::Values::new())),
            Expr::VectorSelector(v) => {
                let (floats, hists) = self.select(v, t, self.window.lookback, true)?;
                let floats = floats.into_iter().map(|(m, p)| (m, p[0].1));
                let hists = hists
                    .into_iter()
                    .filter_map(|(m, mut p)| Some((m, p.pop()?.1)));
                Ok((floats.collect(), hists.collect()))
            }
            Expr::Call(f) => {
                if f.func.name.starts_with("sort") && !self.window.instant && !self.log {
                    self.note("PromQL warning: sort is ineffective for range queries since results are always ordered by labels", e)
                }
                let saved = std::mem::replace(&mut self.pick, f.func.name);
                let result = self.function(f, t);
                self.pick = saved;
                result
            }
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
            Expr::Aggregate(a) => self.unpicked(|eval| {
                let (floats, hists) = eval.both(&a.expr, t)?;
                Ok((eval.group(e, a, floats, &hists, t)?, hist::group(a, hists)))
            }),
            Expr::Binary(b) => self.unpicked(|eval| {
                let mut side = |operand: &Expr| -> Result<binary::Cells> {
                    let (floats, hists) = eval.both(operand, t)?;
                    let floats = floats.into_iter().map(|(m, x)| (m, Cell::Float(x)));
                    let hists = hists.into_iter().map(|(m, h)| (m, Cell::Hist(h.into())));
                    Ok(floats.chain(hists).collect())
                };
                let (lhs, rhs) = (side(&b.lhs)?, side(&b.rhs)?);
                let (mut floats, mut hists) = (vec![], hist::Values::new());
                let (cells, dropped) = binary::combine(b, lhs, rhs)?;
                if let Some(text) = dropped {
                    eval.note(text, e)
                }
                for (m, cell) in cells {
                    match cell {
                        Cell::Float(x) => floats.push((m, x)),
                        Cell::Hist(h) => drop(hists.insert(m, *h)),
                    }
                }
                Ok((floats, hists))
            }),
            _ => Err(validation("unsupported expression type")),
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
) -> Result<(Series, hist::Histograms, Notes)> {
    let mut adjusted = w.clone();
    let log = logs.is_some();
    let mut rewritten = None;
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
        &**rewritten.insert(Box::new(rewrite_negated_extremes(copy)))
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
        notes: Notes::default(),
        unnamed: false,
    };
    let notes = |engine: Eval| {
        let read = store.iter().flat_map(|s| s.warnings.borrow().clone());
        Notes {
            read: note.iter().cloned().chain(read).collect(),
            ..engine.notes
        }
    };
    if e.value_type() == parser::value::ValueType::Matrix {
        let ranges = engine.matrix(e, w.end)?;
        let notes = notes(engine);
        let notes = Notes {
            expr: rewritten,
            ..notes
        };
        return Ok((ranges.floats, ranges.hists, notes));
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
    let notes = notes(engine);
    let notes = Notes {
        expr: rewritten,
        ..notes
    };
    Ok((result, hist_result, notes))
}
