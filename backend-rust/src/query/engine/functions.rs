use super::*;
use chrono::{Datelike, Timelike};
use promql_parser::label::MatchOp;

fn string(arg: &Expr) -> Result<&str> {
    match arg {
        Expr::StringLiteral(s) => Ok(&s.val),
        Expr::Paren(p) => string(&p.expr),
        _ => Err(validation("expected string argument")),
    }
}
fn valid_label(name: &str) -> Result<()> {
    if name.is_empty()
        || name
            .bytes()
            .enumerate()
            .any(|(i, b)| !(b == b'_' || b.is_ascii_alphabetic() || i > 0 && b.is_ascii_digit()))
    {
        return Err(validation("invalid label name"));
    }
    Ok(())
}
fn absent(arg: &Expr) -> Vector {
    let mut labels = Labels::new();
    let selector = match arg {
        Expr::VectorSelector(v) => Some(v),
        Expr::MatrixSelector(m) => Some(&m.vs),
        _ => None,
    };
    if let Some(v) = selector {
        let mut seen = BTreeSet::new();
        for m in &v.matchers.matchers {
            if m.name != "__name__"
                && m.op == MatchOp::Equal
                && !m.value.is_empty()
                && seen.insert(&m.name)
            {
                labels.insert(m.name.clone(), m.value.clone());
            } else {
                labels.remove(&m.name);
            }
        }
    }
    vec![(labels, 1.)]
}
fn calendar(op: &str, x: f64) -> Result<f64> {
    let Some(dt) = DateTime::from_timestamp(x.trunc() as i64, 0) else {
        return Ok(f64::NAN);
    };
    Ok(match op {
        "year" => dt.year() as f64,
        "month" => dt.month() as f64,
        "day_of_month" => dt.day() as f64,
        "day_of_week" => dt.weekday().num_days_from_sunday() as f64,
        "day_of_year" => dt.ordinal() as f64,
        "hour" => dt.hour() as f64,
        "minute" => dt.minute() as f64,
        "days_in_month" => (28..=31)
            .rev()
            .find(|&n| dt.with_day(n).is_some())
            .unwrap_or(28) as f64,
        _ => return Err(validation(&format!("unsupported function {op}"))),
    })
}
fn order(v: &mut Vector, descending: bool) {
    v.sort_by(|(_, x), (_, y)| match (x.is_nan(), y.is_nan()) {
        (true, false) => std::cmp::Ordering::Greater,
        (false, true) => std::cmp::Ordering::Less,
        _ if descending => y.total_cmp(x),
        _ => x.total_cmp(y),
    });
}
impl Eval<'_> {
    pub(super) fn scalar(&mut self, expr: &Expr, t: i64) -> Result<f64> {
        let values = self.eval(expr, t)?;
        Ok(if values.len() == 1 {
            values[0].1
        } else {
            f64::NAN
        })
    }
    pub(super) fn group(
        &mut self,
        e: &Expr,
        a: &parser::AggregateExpr,
        mut values: Vector,
        hists: &hist::Values,
        t: i64,
    ) -> Result<Vector> {
        let op = a.op.to_string();
        let param = a.param.as_deref();
        let field = if op == "count_values" {
            let name = string(param.ok_or_else(invalid)?)?;
            valid_label(name)?;
            Some(name)
        } else {
            None
        };
        let parameter = if field.is_none()
            && let Some(p) = param
        {
            self.scalar(p, t)?
        } else {
            0.
        };
        if op == "quantile" && !(values.is_empty() && hists.is_empty()) {
            self.check_quantile(parameter, param.ok_or_else(invalid)?);
        }
        if matches!(op.as_str(), "count" | "group") {
            values.extend(hists.keys().map(|m| (m.clone(), 0.)))
        } else if !hists.is_empty() && !matches!(op.as_str(), "sum" | "avg" | "count_values") {
            let about = if matches!(op.as_str(), "topk" | "bottomk") {
                e
            } else {
                &a.expr
            };
            self.note(
                format!("PromQL info: ignored histogram in {op} aggregation"),
                about,
            );
        }
        let mut groups = BTreeMap::<Labels, Vector>::new();
        let texts = field.map(|_| hists.iter().map(|(m, h)| (m, hist::text(h))));
        for (m, text) in texts.into_iter().flatten() {
            let mut labels = m.clone();
            grouped(&mut labels, a);
            labels.extend(field.map(|field| (field.to_owned(), text)));
            groups.entry(labels).or_default().push((m.clone(), 0.));
        }
        for (m, x) in values {
            let mut labels = m.clone();
            grouped(&mut labels, a);
            labels.extend(field.map(|field| (field.to_owned(), number(x))));
            groups.entry(labels).or_default().push((m, x));
        }
        let mut result = vec![];
        for (labels, mut points) in groups {
            if matches!(op.as_str(), "topk" | "bottomk") {
                order(&mut points, op == "topk");
                result.extend(points.into_iter().take(parameter as usize));
                continue;
            }
            let values: Vec<_> = points.into_iter().map(|(_, x)| x).collect();
            let x = match op.as_str() {
                "count_values" => values.len() as f64,
                "quantile" => quantile(parameter, values),
                _ => aggregate(&op, &values)?,
            };
            result.push((labels, x));
        }
        Ok(result)
    }
    pub(super) fn function(&mut self, f: &parser::Call, t: i64) -> Result<Both> {
        let op = f.func.name;
        let floats = |v: Vector| Ok((v, hist::Values::new()));
        if op.starts_with("histogram_") {
            return floats(self.hist_function(f, t)?);
        }
        let args = &f.args.args;
        let single = |x| floats(vec![(Labels::new(), x)]);
        if args.is_empty() {
            return single(match op {
                "time" => t as f64 / 1000.,
                "pi" => std::f64::consts::PI,
                _ => calendar(op, t as f64 / 1000.)?,
            });
        }
        let arg = bare(&args[0]);
        let range = if op == "quantile_over_time" {
            bare(&args[1])
        } else {
            arg
        };
        if matches!(
            range,
            Expr::MatrixSelector(_) | Expr::Subquery(_) | Expr::Extension(_)
        ) {
            let p = match op {
                "quantile_over_time" => self.scalar(arg, t)?,
                "predict_linear" => self.scalar(&args[1], t)?,
                _ => 0.,
            };
            let Ranges {
                floats: mut series,
                mut hists,
                end,
                width,
            } = self.matrix(range, t)?;
            if op == "absent_over_time" {
                return floats(if series.is_empty() && hists.is_empty() {
                    absent(range)
                } else {
                    vec![]
                });
            }
            if matches!(op, "present_over_time" | "count_over_time") {
                for (labels, points) in std::mem::take(&mut hists) {
                    let points = points.into_iter().map(|(at, _)| (at, 0.));
                    series.entry(labels).or_default().extend(points)
                }
            }
            if op == "quantile_over_time" && !series.is_empty() {
                self.check_quantile(p, arg)
            }
            let named = |labels: &Labels| labels.get("__name__").cloned();
            let first = series.keys().next().and_then(named).filter(|name| {
                !self.log
                    && matches!(op, "rate" | "increase")
                    && !["_total", "_sum", "_count", "_bucket"]
                        .iter()
                        .any(|suffix| name.ends_with(suffix))
            });
            if let Some(name) = first
                && series.values().any(|points| !points.is_empty())
            {
                self.note(
                    format!(
                        "PromQL info: metric might not be a counter, name does not end in _total/_sum/_count/_bucket: {}",
                        params::quote(name.as_bytes())
                    ),
                    range,
                );
            }
            let renamed = |mut labels: Labels| {
                if self.log || !matches!(op, "first_over_time" | "last_over_time") {
                    labels.remove("__name__");
                }
                labels
            };
            let (mut result, mut kept) = (vec![], hist::Values::new());
            for (labels, points) in series {
                if let Some(x) = range_value(op, &points, end, width, self.log, p)? {
                    result.push((renamed(labels), x));
                }
            }
            let mut counters = BTreeSet::new();
            for (labels, points) in hists {
                match hist::reduce(op, &points, end, width)? {
                    Some(binary::Cell::Hist(h)) => {
                        // Every stored distribution is read as a counter.
                        let stored = match range {
                            Expr::Subquery(s) => matches!(bare(&s.expr), Expr::VectorSelector(_)),
                            _ => true,
                        };
                        if matches!(op, "delta" | "idelta") && stored {
                            counters.extend(named(&labels))
                        }
                        kept.insert(renamed(labels), *h);
                    }
                    Some(binary::Cell::Float(x)) => result.push((renamed(labels), x)),
                    None => {}
                }
            }
            for name in counters {
                self.note(
                    format!(
                        "PromQL warning: this native histogram metric is not a gauge: {}",
                        params::quote(name.as_bytes())
                    ),
                    range,
                );
            }
            return Ok((result, kept));
        }
        if op == "timestamp"
            && let Expr::VectorSelector(v) = arg
        {
            let (numbers, hists) = self.select(v, t, self.window.lookback, true)?;
            let numbers = numbers.into_iter().map(|(m, p)| (m, p[0].0));
            let hists = hists.into_iter().map(|(m, p)| (m, p[0].0));
            let times = numbers.chain(hists).map(|(mut m, at)| {
                m.remove("__name__");
                (m, at as f64 / 1000.)
            });
            return floats(times.collect());
        }
        let (mut input, hists) = self.both(arg, t)?;
        if op == "absent" {
            return floats(if input.is_empty() && hists.is_empty() {
                absent(arg)
            } else {
                vec![]
            });
        }
        match op {
            "scalar" => {
                return single(if input.len() == 1 {
                    input[0].1
                } else {
                    f64::NAN
                });
            }
            "sort" | "sort_desc" => {
                order(&mut input, op == "sort_desc");
                return floats(input);
            }
            "label_join" | "label_replace" => {
                let dest = string(&args[1])?;
                valid_label(dest)?;
                let pattern = string(&args[2])?;
                let fields = args[3..]
                    .iter()
                    .map(|a| string(a))
                    .collect::<Result<Vec<_>>>()?;
                let re = if op == "label_replace" {
                    Some(go_regex::matcher(fields[1]).map_err(|_| {
                        validation(&format!(
                            "invalid regular expression in label_replace(): {}",
                            fields[1]
                        ))
                    })?)
                } else {
                    None
                };
                let mut seen = BTreeSet::new();
                let mut relabel = |m: &mut Labels| {
                    let get = |key: &str| m.get(key).map_or("", String::as_str);
                    let value = if let Some(re) = &re {
                        re.captures(get(fields[0])).map(|caps| {
                            let mut buf = String::new();
                            caps.expand(pattern, &mut buf);
                            buf
                        })
                    } else {
                        Some(
                            fields
                                .iter()
                                .map(|k| get(k))
                                .collect::<Vec<_>>()
                                .join(pattern),
                        )
                    };
                    if let Some(value) = value {
                        if value.is_empty() {
                            m.remove(dest);
                        } else {
                            m.insert(dest.into(), value);
                        }
                    }
                    if !seen.insert(m.clone()) {
                        return Err(validation(
                            "vector cannot contain metrics with the same labelset",
                        ));
                    }
                    Ok(())
                };
                for (m, _) in &mut input {
                    relabel(m)?
                }
                let mut kept = hist::Values::new();
                for (mut m, h) in hists {
                    relabel(&mut m)?;
                    kept.insert(m, h);
                }
                return Ok((input, kept));
            }
            _ => {}
        }
        let mut lo = f64::NEG_INFINITY;
        let mut hi = f64::INFINITY;
        if matches!(op, "clamp" | "clamp_min") {
            lo = self.scalar(&args[1], t)?
        }
        if matches!(op, "clamp" | "clamp_max") {
            hi = self.scalar(args.last().ok_or_else(invalid)?, t)?
        }
        if lo > hi {
            return floats(vec![]);
        }
        let scale = if op == "round" && args.len() > 1 {
            1. / self.scalar(&args[1], t)?
        } else {
            1.
        };
        for (m, v) in &mut input {
            m.remove("__name__");
            let x = *v;
            *v = match op {
                "clamp" | "clamp_max" | "clamp_min" => {
                    if lo.is_nan() || hi.is_nan() {
                        f64::NAN
                    } else {
                        x.clamp(lo, hi)
                    }
                }
                "timestamp" => t as f64 / 1000.,
                "abs" => x.abs(),
                "ceil" => x.ceil(),
                "floor" => x.floor(),
                "round" => (x * scale + 0.5).floor() / scale,
                "sqrt" => x.sqrt(),
                "vector" => x,
                "ln" => x.ln(),
                "log10" => x.log10(),
                "log2" => x.log2(),
                "exp" => x.exp(),
                "sgn" => {
                    if x == 0. {
                        0.
                    } else {
                        x.signum()
                    }
                }
                "sin" => x.sin(),
                "sinh" => x.sinh(),
                "asin" => x.asin(),
                "asinh" => x.asinh(),
                "cos" => x.cos(),
                "cosh" => x.cosh(),
                "acos" => x.acos(),
                "acosh" => x.acosh(),
                "tan" => x.tan(),
                "tanh" => x.tanh(),
                "atan" => x.atan(),
                "atanh" => x.atanh(),
                "rad" => x.to_radians(),
                "deg" => x.to_degrees(),
                _ => calendar(op, x)?,
            }
        }
        floats(input)
    }
}
