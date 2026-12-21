use super::*;

/// A range query has a sample at `start` and every `step` after it up to `end`;
/// an instant query (zero `step`) one at `end`. Each sample counts the spans
/// that started in the step before it, or for an instant query from `start` to
/// `end`.
#[derive(Clone, Copy, Debug)]
pub struct MetricsRequest<'a> {
    pub project_id: uuid::Uuid,
    pub query: &'a Query,
    pub start: DateTime<Utc>,
    pub end: DateTime<Utc>,
    pub step: TimeDelta,
}

#[derive(Clone, PartialEq, Debug, Default)]
pub struct Label {
    pub key: String,
    pub value: Value,
}

#[derive(Clone, Copy, PartialEq, Debug)]
pub struct Sample {
    pub t: DateTime<Utc>,
    pub v: f64,
}

#[derive(Clone, PartialEq, Debug, Default)]
pub struct Series {
    pub labels: Vec<Label>,
    pub samples: Vec<Sample>,
}

#[derive(Clone, PartialEq, Debug, Default)]
pub struct MetricsResult {
    pub series: Vec<Series>,
    pub instant: bool,
}

pub(super) const QUANTILE_LABEL: &str = "p";
pub(super) const BUCKET_LABEL: &str = "__bucket";

#[derive(Clone, Debug, Default)]
pub(super) struct Cell {
    pub count: i64,
    sum: f64,
    mean: f64,
    min: f64,
    max: f64,
    values: Vec<f64>,
    has_value: bool,
}

#[derive(Clone, Debug, Default)]
pub(super) struct SeriesAcc {
    pub labels: Vec<Label>,
    pub cells: HashMap<usize, Cell>,
}

const MAX_LABEL_BYTES: usize = 32 << 20;
pub const MAX_METRIC_POINTS: usize = 1_000_000;

#[derive(Clone, Debug)]
pub(super) struct MetricStore {
    pub series: HashMap<String, SeriesAcc>,
    pub points: usize,
    pub fanout: usize,
    label_bytes: usize,
    pub max_series: usize,
    pub max_points: usize,
}

impl MetricStore {
    pub(super) fn new(points: usize, fanout: usize) -> MetricStore {
        MetricStore {
            series: HashMap::new(),
            points,
            fanout,
            label_bytes: 0,
            max_series: MAX_SERIES,
            max_points: MAX_METRIC_POINTS,
        }
    }

    pub(super) fn cell(&mut self, labels: &[Label], k: usize) -> Result<&mut Cell, Error> {
        let key = labels_key(labels);
        if !self.series.contains_key(&key) {
            let count = (self.series.len() + 1) * self.fanout;
            if count > self.max_series {
                return Err(execution(format!(
                    "the query produced more than {} series; group by fewer attributes",
                    self.max_series
                )));
            }
            if count > self.max_points / self.points {
                return Err(execution(format!(
                    "the query exceeds {} total points; increase the step or group by fewer attributes",
                    self.max_points
                )));
            }
            self.label_bytes += key.len() * self.fanout;
            if self.label_bytes > MAX_LABEL_BYTES {
                return Err(execution(format!(
                    "metric labels exceed {MAX_LABEL_BYTES} bytes"
                )));
            }
        }
        let acc = self.series.entry(key).or_insert_with(|| SeriesAcc {
            labels: labels.to_vec(),
            cells: HashMap::new(),
        });
        Ok(acc.cells.entry(k).or_default())
    }
}

pub fn validate_range(start: DateTime<Utc>, end: DateTime<Utc>) -> Result<(), Error> {
    if end < start {
        return Err(bad_data("the end must not be before the start"));
    }
    if end - start > MAX_RANGE {
        return Err(bad_data(format!(
            "the range is longer than the {} a query may read",
            go_delta(MAX_RANGE)
        )));
    }
    // Metrics may read one full step before start. Whole traces need the
    // margin on both sides. Keep all storage bounds representable as nanoseconds.
    if start < DateTime::from_timestamp_nanos(i64::MIN) + (MAX_RANGE + TRACE_MARGIN)
        || end > DateTime::from_timestamp_nanos(i64::MAX) - TRACE_MARGIN
    {
        return Err(bad_data(
            "the time range is outside the supported nanosecond timestamps",
        ));
    }
    Ok(())
}

fn go_delta(d: TimeDelta) -> String {
    go_duration(d.num_nanoseconds().unwrap_or(i64::MAX))
}

fn unix_nanos(t: DateTime<Utc>) -> i64 {
    t.timestamp_nanos_opt().unwrap_or_default()
}

/// A metrics query in progress: the traces storage selects with `select` are
/// handed to `observe_trace`, and `finish` turns what they counted into series.
pub struct Metrics<'a> {
    req: MetricsRequest<'a>,
    m: &'a MetricsAggregate,
    instant: bool,
    points: usize,
    read_after: DateTime<Utc>,
    end_ns: i64,
    after_ns: i64,
    step_ns: i64,
    store: MetricStore,
    cmp: Option<Comparison>,
}

impl<'a> Metrics<'a> {
    pub fn new(req: MetricsRequest<'a>) -> Result<Metrics<'a>, Error> {
        let Some(m) = &req.query.metrics else {
            return Err(bad_data(
                "the query has no metrics function such as rate() or count_over_time()",
            ));
        };
        validate_range(req.start, req.end)?;
        if req.step > MAX_RANGE || req.step < TimeDelta::zero() {
            return Err(bad_data(format!(
                "step must be between zero and {}",
                go_delta(MAX_RANGE)
            )));
        }
        let step_ns = req.step.num_nanoseconds().unwrap_or(i64::MAX);
        let instant = step_ns == 0;
        let mut points = 1;
        let mut read_after = req.start;
        if !instant {
            let steps = (req.end - req.start).num_nanoseconds().unwrap_or(i64::MAX) / step_ns;
            if steps >= MAX_POINTS_PER_SERIES {
                return Err(bad_data(format!(
                    "exceeded maximum resolution of {MAX_POINTS_PER_SERIES} points per series; increase the step"
                )));
            }
            points = steps as usize + 1;
            read_after = req.start - req.step;
        }
        Ok(Metrics {
            req,
            m,
            instant,
            points,
            read_after,
            end_ns: unix_nanos(req.end),
            after_ns: unix_nanos(read_after),
            step_ns,
            store: MetricStore::new(points, m.quantiles.len().max(1)),
            cmp: Comparison::new(m),
        })
    }

    /// Lets a test lower the limits on what a query may produce.
    #[cfg(test)]
    pub fn with_limits(mut self, max_points: usize, max_series: usize) -> Metrics<'a> {
        self.store.max_points = max_points;
        self.store.max_series = max_series;
        self
    }

    /// The spans the query reads.
    pub fn select(&self) -> Select {
        Select {
            project_id: self.req.project_id,
            after: self.read_after,
            until: self.req.end,
            filter: self.req.query.predicate(),
            whole_traces: !self.req.query.span_local(),
            margin: TRACE_MARGIN,
        }
    }

    /// Buckets are open on the left and closed on the right.
    fn bucket_of(&self, ts: i64) -> Option<usize> {
        if ts <= self.after_ns || ts > self.end_ns {
            return None;
        }
        if self.instant {
            return Some(0);
        }
        let k = (ts - self.after_ns - 1) / self.step_ns;
        (k < self.points as i64).then_some(k as usize)
    }

    fn add(&mut self, labels: &[Label], k: usize, v: f64, has_value: bool) -> Result<(), Error> {
        let c = self.store.cell(labels, k)?;
        c.count += 1;
        if has_value {
            if !c.has_value || v < c.min {
                c.min = v;
            }
            if !c.has_value || v > c.max {
                c.max = v;
            }
            c.has_value = true;
            match self.m.func.as_str() {
                "sum_over_time" => c.sum += v,
                "avg_over_time" => c.mean = update_mean(c.mean, v, c.count),
                "quantile_over_time" => c.values.push(v),
                _ => {}
            }
        }
        Ok(())
    }

    fn observe(&mut self, ctx: &Ctx, t: &Trace, b: Bound) -> Result<(), Error> {
        let Some(k) = self.bucket_of(t.spans[b.span].start() as i64) else {
            return Ok(());
        };
        let m = self.m;
        if let Some(cmp) = &mut self.cmp {
            return cmp.observe(ctx, m, &mut self.store, t, b, k);
        }
        let mut labels: Vec<Label> =
            m.by.iter()
                .map(|a| Label {
                    key: a.text.clone(),
                    value: a.value(t, b),
                })
                .collect();
        if m.func == "rate" || m.func == "count_over_time" {
            return self.add(&labels, k, 0.0, false);
        }
        let v = match m.attr.as_ref().and_then(|a| a.value(t, b).number()) {
            Some(v) if v.is_finite() => v,
            _ => return Ok(()),
        };
        if m.func == "histogram_over_time" {
            labels.push(Label {
                key: BUCKET_LABEL.into(),
                value: Value::float(histogram_bucket(v)),
            });
        }
        self.add(&labels, k, v, true)
    }

    /// Counts the spans of one trace that come through the query's pipeline.
    /// Each stage partitions or deduplicates its input, so a span can contribute
    /// to only one output set.
    pub fn observe_trace(&mut self, ctx: &Ctx, t: &Trace) -> Result<(), Error> {
        let pipeline = &self.req.query.pipeline;
        for set in pipeline.eval(ctx, t, vec![Selected::all(t)]) {
            for b in set.spans {
                ctx.check()?;
                self.observe(ctx, t, b)?;
            }
        }
        ctx.check()
    }

    pub fn finish(mut self, ctx: &Ctx) -> Result<MetricsResult, Error> {
        let (m, req, instant, points) = (self.m, self.req, self.instant, self.points);
        let step_seconds = go_seconds(if instant {
            (req.end - req.start).num_nanoseconds().unwrap_or(i64::MAX)
        } else {
            self.step_ns
        });
        let time_of = |k: usize| match instant {
            true => req.end,
            false => req.start + req.step * k as i32,
        };
        if m.func == "quantile_over_time" {
            for acc in self.store.series.values_mut() {
                for c in acc.cells.values_mut() {
                    ctx.check()?;
                    c.values.sort_by(f64::total_cmp);
                }
            }
        }
        let mut out: Vec<Series> = Vec::new();
        let mut emit = |labels: Vec<Label>,
                        cells: &HashMap<usize, Cell>,
                        value: &dyn Fn(&Cell) -> Option<f64>,
                        fill: bool| {
            let mut s = Series {
                labels,
                samples: Vec::new(),
            };
            for k in 0..points {
                if k % 256 == 0 && ctx.done() {
                    return;
                }
                let Some(c) = cells.get(&k) else {
                    if fill {
                        s.samples.push(Sample {
                            t: time_of(k),
                            v: 0.0,
                        });
                    }
                    continue;
                };
                // JSON holds no NaN or infinity.
                if let Some(v) = value(c)
                    && v.is_finite()
                {
                    s.samples.push(Sample { t: time_of(k), v });
                }
            }
            if !s.samples.is_empty() {
                out.push(s);
            }
        };
        let mut series: Vec<(&String, &SeriesAcc)> = match &self.cmp {
            Some(cmp) => cmp.series(m, &self.store).into_iter().collect(),
            None => self.store.series.iter().collect(),
        };
        series.sort_by(|a, b| a.0.cmp(b.0));
        for (_, acc) in series {
            ctx.check()?;
            let labels = acc.labels.clone();
            let valued = |v: f64, c: &Cell| c.has_value.then_some(v);
            match m.func.as_str() {
                "rate" => emit(
                    labels,
                    &acc.cells,
                    &|c: &Cell| (step_seconds > 0.0).then(|| c.count as f64 / step_seconds),
                    true,
                ),
                "count_over_time" | "histogram_over_time" | "compare" => {
                    emit(labels, &acc.cells, &|c: &Cell| Some(c.count as f64), true)
                }
                "min_over_time" => emit(labels, &acc.cells, &|c: &Cell| valued(c.min, c), false),
                "max_over_time" => emit(labels, &acc.cells, &|c: &Cell| valued(c.max, c), false),
                "sum_over_time" => emit(labels, &acc.cells, &|c: &Cell| valued(c.sum, c), false),
                "avg_over_time" => emit(labels, &acc.cells, &|c: &Cell| valued(c.mean, c), false),
                "quantile_over_time" => {
                    for &q in &m.quantiles {
                        ctx.check()?;
                        let mut q_labels = labels.clone();
                        q_labels.push(Label {
                            key: QUANTILE_LABEL.into(),
                            value: Value::float(q),
                        });
                        emit(
                            q_labels,
                            &acc.cells,
                            &|c: &Cell| {
                                (!c.values.is_empty()).then(|| sorted_quantile(&c.values, q))
                            },
                            false,
                        );
                    }
                }
                _ => {}
            }
        }
        if let Some(second) = &req.query.second {
            out = apply_second_stage(ctx, second, out);
        }
        ctx.check()?;
        Ok(MetricsResult {
            series: out,
            instant,
        })
    }
}

/// A duration in seconds, as Go's Duration.Seconds computes it.
fn go_seconds(ns: i64) -> f64 {
    (ns / 1_000_000_000) as f64 + (ns % 1_000_000_000) as f64 / 1e9
}

/// The upper bound of the power-of-two bucket a value falls in, as Tempo's
/// histogram_over_time buckets it.
pub(super) fn histogram_bucket(v: f64) -> f64 {
    if v <= 0.0 {
        return 0.0;
    }
    if !v.is_finite() {
        return 1.0;
    }
    let bits = v.to_bits();
    let (exponent, fraction) = (bits >> 52, bits & ((1 << 52) - 1));
    if exponent == 0 {
        return f64::from_bits(fraction.next_power_of_two());
    }
    if fraction == 0 {
        return v;
    }
    f64::from_bits((exponent + 1) << 52)
}

/// Interpolates linearly between the closest ranks, as Prometheus'
/// quantile_over_time does.
#[cfg(test)]
pub(super) fn quantile(values: &mut [f64], q: f64) -> f64 {
    values.sort_by(f64::total_cmp);
    sorted_quantile(values, q)
}

fn sorted_quantile(values: &[f64], q: f64) -> f64 {
    let rank = q * (values.len() - 1) as f64;
    let (lower, upper) = (rank.floor(), rank.ceil());
    if lower == upper {
        return values[lower as usize];
    }
    values[lower as usize] * (upper - rank) + values[upper as usize] * (rank - lower)
}

pub(super) fn labels_key(labels: &[Label]) -> String {
    let mut b = String::new();
    for l in labels {
        b.push_str(&go_quote(&l.key));
        b.push('=');
        b.push_str(&go_quote(&l.value.key()));
        b.push(',');
    }
    b
}

/// Keeps, at each sample time, the n series with the highest (topk) or lowest
/// (bottomk) values.
pub(super) fn apply_second_stage(ctx: &Ctx, s: &SecondStage, series: Vec<Series>) -> Vec<Series> {
    let mut by_time: HashMap<i64, Vec<(usize, f64)>> = HashMap::new();
    for (i, ser) in series.iter().enumerate() {
        if ctx.done() {
            return Vec::new();
        }
        for sample in &ser.samples {
            by_time
                .entry(unix_nanos(sample.t))
                .or_default()
                .push((i, sample.v));
        }
    }
    let mut keep: HashSet<(usize, i64)> = HashSet::new();
    for (t, mut refs) in by_time {
        if ctx.done() {
            return Vec::new();
        }
        refs.sort_by(|a, b| {
            let (a, b) = if s.func == "bottomk" { (b, a) } else { (a, b) };
            if a.1 > b.1 {
                Ordering::Less
            } else if a.1 < b.1 {
                Ordering::Greater
            } else {
                Ordering::Equal
            }
        });
        for r in refs.iter().take(s.n) {
            keep.insert((r.0, t));
        }
    }
    let mut out = Vec::new();
    for (i, ser) in series.into_iter().enumerate() {
        if ctx.done() {
            return Vec::new();
        }
        let samples: Vec<Sample> = ser
            .samples
            .into_iter()
            .filter(|sample| keep.contains(&(i, unix_nanos(sample.t))))
            .collect();
        if !samples.is_empty() {
            out.push(Series {
                labels: ser.labels,
                samples,
            });
        }
    }
    out
}

impl Series {
    /// A series' labels as Prometheus labels, sorted by name, which a dashboard
    /// widget is drawn from. Typed groups stay distinct even when their text is
    /// identical, and a leading # in a literal string is escaped.
    pub fn prom_labels(&self) -> Vec<(String, String)> {
        let mut out: Vec<(String, String)> = self
            .labels
            .iter()
            .map(|l| {
                let mut value = l.value.text();
                match l.value.k {
                    // Shared dashboards strip empty Prometheus labels, which would
                    // merge compare() values from distinct attributes.
                    Kind::String if value.is_empty() => value = "#empty".into(),
                    Kind::String if value.starts_with('#') => value.insert(0, '#'),
                    Kind::Nil => value = "#nil".into(),
                    Kind::Array => value = format!("#array:{}", l.value.key()),
                    Kind::Int | Kind::Float | Kind::Bool
                        if l.key != QUANTILE_LABEL && l.key != BUCKET_LABEL =>
                    {
                        value = format!("#{}:{value}", l.value.type_name())
                    }
                    _ => {}
                }
                (l.key.clone(), value)
            })
            .collect();
        out.sort_by(|a, b| a.0.cmp(&b.0));
        out
    }
}
