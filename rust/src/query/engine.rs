use super::*;
use promql_parser::parser::value::ValueType;

pub(super) fn points(
    db: &telemetry::Connection,
    id: &str,
    start: i64,
    end: i64,
    filters: &Query,
    metadata: bool,
) -> Result<Series> {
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
    let mut statement=db.prepare(&format!("SELECT {select} FROM metric_points WHERE project_id=? AND recorded_at BETWEEN ? AND ? {suffix}"))?;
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
        "max" => values.iter().copied().fold(f64::NEG_INFINITY, f64::max),
        "min" => values.iter().copied().fold(f64::INFINITY, f64::min),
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
) -> Result<Option<f64>> {
    if points.is_empty() {
        return Ok(None);
    }
    if op == "rate" && log {
        return Ok(Some(points.len() as f64 * 1000. / range as f64));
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

struct Eval<'a> {
    source: &'a Series,
    log: bool,
    remaining: usize,
}
impl Eval<'_> {
    fn select(&mut self, v: &VectorSelector, t: i64, range: i64, op: &str) -> Result<Vector> {
        if v.at.is_some() || v.offset.is_some() || !v.matchers.or_matchers.is_empty() {
            return Err(validation("unsupported selector modifier"));
        }
        let mut result = vec![];
        let exact = v
            .name
            .as_ref()
            .is_some_and(|s| self.source.keys().any(|m| m.get("__name__") == Some(s)));
        for (m, points) in self.source {
            let mut labels = m.clone();
            if !self.log {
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
            if !matches(v, &labels) {
                continue;
            }
            let lo = points.partition_point(|p| p.0 <= t - range);
            let hi = points.partition_point(|p| p.0 <= t);
            if hi <= lo {
                continue;
            }
            let charge = if op.is_empty() { 1 } else { hi - lo };
            self.remaining = self
                .remaining
                .checked_sub(charge)
                .ok_or(validation("too many query samples"))?;
            if op.is_empty() {
                result.push((labels, points[hi - 1].1));
            } else if let Some(value) = range_value(op, &points[lo..hi], t, range, self.log)? {
                if op != "last_over_time" {
                    labels.remove("__name__");
                }
                result.push((labels, value));
            }
            if result.len() > 10000 {
                return Err(validation("too many series"));
            }
        }
        Ok(result)
    }
    fn eval(&mut self, e: &Expr, t: i64) -> Result<Vector> {
        match e {
            Expr::NumberLiteral(n) => Ok(vec![(Labels::new(), n.val)]),
            Expr::Paren(p) => self.eval(&p.expr, t),
            Expr::Unary(u) => Ok(self
                .eval(&u.expr, t)?
                .into_iter()
                .map(|(m, x)| (m, -x))
                .collect()),
            Expr::VectorSelector(v) => self.select(v, t, 300000, ""),
            Expr::Aggregate(a) => {
                let mut groups = BTreeMap::<Labels, Vec<f64>>::new();
                for (mut m, x) in self.eval(&a.expr, t)? {
                    m.retain(|k, _| match &a.modifier {
                        None => false,
                        Some(LabelModifier::Include(keys)) => keys.labels.contains(k),
                        Some(LabelModifier::Exclude(keys)) => {
                            k != "__name__" && !keys.labels.contains(k)
                        }
                    });
                    groups.entry(m).or_default().push(x);
                }
                groups
                    .into_iter()
                    .map(|(m, x)| Ok((m, aggregate(&a.op.to_string(), &x)?)))
                    .collect()
            }
            Expr::Call(f) => {
                let op = f.func.name;
                if op == "time" {
                    return Ok(vec![(Labels::new(), t as f64 / 1000.)]);
                }
                if f.args.args.len() != 1 {
                    return Err(validation("unsupported function arguments"));
                }
                let arg = &*f.args.args[0];
                if let Expr::MatrixSelector(r) = arg {
                    let range = r.range.as_millis().min(63158400001) as i64;
                    return self.select(&r.vs, t, range, op);
                }
                let input = self.eval(arg, t)?;
                if op == "scalar" {
                    return Ok(vec![(
                        Labels::new(),
                        if input.len() == 1 {
                            input[0].1
                        } else {
                            f64::NAN
                        },
                    )]);
                }
                input
                    .into_iter()
                    .map(|(mut m, x)| {
                        m.remove("__name__");
                        Ok((
                            m,
                            match op {
                                "abs" => x.abs(),
                                "ceil" => x.ceil(),
                                "floor" => x.floor(),
                                "round" => x.round(),
                                "sqrt" => x.sqrt(),
                                "vector" => x,
                                "ln" => x.ln(),
                                "log10" => x.log10(),
                                "exp" => x.exp(),
                                _ => return Err(validation("unsupported function")),
                            },
                        ))
                    })
                    .collect()
            }
            Expr::Binary(b) => {
                if b.modifier.is_some() {
                    return Err(validation("unsupported vector matching"));
                }
                let mut lhs = self.eval(&b.lhs, t)?;
                let mut rhs = self.eval(&b.rhs, t)?;
                let flip = b.lhs.value_type() == ValueType::Scalar;
                if flip {
                    std::mem::swap(&mut lhs, &mut rhs);
                }
                let scalar = flip || b.rhs.value_type() == ValueType::Scalar;
                let values: BTreeMap<_, _> = rhs
                    .into_iter()
                    .map(|(mut m, x)| {
                        m.remove("__name__");
                        (m, x)
                    })
                    .collect();
                let mut output = vec![];
                for (mut m, x) in lhs {
                    m.remove("__name__");
                    let empty = Labels::new();
                    let Some(&y) = values.get(if scalar { &empty } else { &m }) else {
                        continue;
                    };
                    let (l, r) = if flip { (y, x) } else { (x, y) };
                    let v = match b.op.to_string().as_str() {
                        "+" => l + r,
                        "-" => l - r,
                        "*" => l * r,
                        "/" => l / r,
                        "%" => l % r,
                        "^" => l.powf(r),
                        _ => return Err(validation("unsupported binary operator")),
                    };
                    output.push((m, v))
                }
                Ok(output)
            }
            _ => Err(validation("unsupported expression type")),
        }
    }
}

fn history(e: &Expr) -> Result<i64> {
    Ok(match e {
        Expr::MatrixSelector(r) => i64::try_from(r.range.as_millis())
            .ok()
            .filter(|n| *n <= 63158400000)
            .ok_or(validation("range too long"))?,
        Expr::VectorSelector(_) => 300000,
        Expr::Aggregate(a) => history(&a.expr)?,
        Expr::Call(f) => f
            .args
            .args
            .iter()
            .map(|a| history(a))
            .collect::<Result<Vec<_>>>()?
            .into_iter()
            .max()
            .unwrap_or_default(),
        Expr::Binary(b) => history(&b.lhs)?.max(history(&b.rhs)?),
        Expr::Unary(u) => history(&u.expr)?,
        Expr::Paren(p) => history(&p.expr)?,
        _ => 0,
    })
}
pub(super) fn evaluate(
    db: &telemetry::Connection,
    id: &str,
    e: &Expr,
    logs: Option<Series>,
    w: &Window,
    filters: &Query,
) -> Result<Series> {
    let log = logs.is_some();
    let source = match logs {
        Some(lines) => lines,
        None => points(db, id, w.start - history(e)?, w.end, filters, false)?,
    };
    let mut engine = Eval {
        source: &source,
        log,
        remaining: 10000000,
    };
    let mut result = Series::new();
    let deadline = Instant::now() + Duration::from_secs(30);
    for t in (w.start..=w.end).step_by(w.step as usize) {
        if Instant::now() > deadline {
            return Err(err(503, "query timed out"));
        }
        for (m, x) in engine.eval(e, t)? {
            result.entry(m).or_default().push((t, x));
        }
    }
    Ok(result)
}
