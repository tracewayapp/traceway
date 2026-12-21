use super::*;
use parser::ast::ExtensionExpr;
use std::sync::{Arc, LazyLock};

#[derive(Debug, Clone)]
pub struct Extended {
    pub selector: parser::MatrixSelector,
    pub smooth: bool,
}

impl ExtensionExpr for Extended {
    fn as_any(&self) -> &dyn std::any::Any {
        self
    }
    fn name(&self) -> &str {
        if self.smooth { "smoothed" } else { "anchored" }
    }
    fn value_type(&self) -> parser::value::ValueType {
        parser::value::ValueType::Matrix
    }
    fn children(&self) -> &[Expr] {
        &[]
    }
    fn with_new_children(&self, _: Vec<Expr>) -> Arc<dyn ExtensionExpr> {
        Arc::new(self.clone())
    }
}

pub fn extended(expr: &Expr) -> Option<&Extended> {
    match expr {
        Expr::Extension(e) => e.expr.as_any().downcast_ref::<Extended>(),
        _ => None,
    }
}

fn check(expr: &mut Expr, selectors: &mut impl Iterator<Item = Option<bool>>) -> Result<()> {
    match expr {
        Expr::Aggregate(a) => {
            if matches!(a.op.to_string().as_str(), "limitk" | "limit_ratio") {
                return Err(err(400, "experimental aggregation disabled"));
            }
            if let Some(p) = &mut a.param {
                check(p, selectors)?
            }
            check(&mut a.expr, selectors)?
        }
        Expr::Call(f) => {
            if f.func.experimental {
                return Err(err(
                    400,
                    &format!("function \"{}\" is not enabled", f.func.name),
                ));
            }
            for a in &mut f.args.args {
                check(a, selectors)?
            }
        }
        Expr::Binary(b) => {
            if b.modifier
                .as_ref()
                .is_some_and(|m| m.fill_values.lhs.is_some() || m.fill_values.rhs.is_some())
            {
                return Err(err(400, "vector matching fill modifiers are disabled"));
            }
            check(&mut b.lhs, selectors)?;
            check(&mut b.rhs, selectors)?;
        }
        Expr::Subquery(s) => check(&mut s.expr, selectors)?,
        Expr::Unary(u) => check(&mut u.expr, selectors)?,
        Expr::Paren(p) => check(&mut p.expr, selectors)?,
        Expr::MatrixSelector(selector) => {
            if let Some(smooth) = selectors.next().flatten() {
                *expr = Expr::Extension(parser::Extension {
                    expr: Arc::new(Extended {
                        selector: selector.clone(),
                        smooth,
                    }),
                });
            }
        }
        _ => {}
    }
    Ok(())
}

/// Go reads `offset nan` as i64::MIN nanoseconds, which promql-parser cannot hold; this offset,
/// a century and a millisecond back, selects as little and marks where Go's text is printed.
pub const NAN_OFFSET_MS: u64 = 3_153_600_000_001;

pub fn parse(input: &str) -> Result<Expr> {
    // The Rust parser lacks extended selectors. Keep its type checking by attaching
    // the modifiers in source order after parsing. Skip comments, strings and subqueries.
    static TOKEN: LazyLock<regex::Regex> = LazyLock::new(|| {
        regex::Regex::new(
        r#"(?i)"(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'|`[^`]*`|#[^\n]*|\[[^\]:]*\](?:\s*offset\s+[-+]?\s*\w+|\s*@\s*(?:(?:start|end)\s*\(\s*\)|[-+]?\s*[\w.]+))*(?:\s*\b(anchored|smoothed)\b)?"#).unwrap()
    });
    let mut modes = Vec::new();
    let mut clean = input.to_owned();
    if input.contains('[') {
        for caps in TOKEN.captures_iter(input) {
            if !caps[0].starts_with('[') {
                continue;
            }
            modes.push(caps.get(1).map(|m| {
                clean.replace_range(m.range(), &" ".repeat(m.len()));
                m.as_str().eq_ignore_ascii_case("smoothed")
            }));
        }
    }
    // Go converts a NaN offset to the smallest time.Duration; promql-parser panics on it.
    static NAN_OFFSET: LazyLock<regex::Regex> = LazyLock::new(|| {
        regex::Regex::new(
            r#""(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'|`[^`]*`|#[^\n]*|(?i:\boffset\s+[+-]?nan\b)"#,
        )
        .unwrap()
    });
    let clean = NAN_OFFSET.replace_all(&clean, |c: &regex::Captures| {
        let text = &c[0];
        if text.to_ascii_lowercase().starts_with("offset") {
            "offset -36500d1ms".to_owned()
        } else {
            text.to_owned()
        }
    });
    let mut expr = parser::parse(&clean).map_err(|e| err(400, &e))?;
    check(&mut expr, &mut modes.into_iter())?;
    Ok(expr)
}

pub fn boundaries(
    values: &[(i64, f64)],
    start: i64,
    end: i64,
    smooth: bool,
    op: &str,
) -> Vec<(i64, f64)> {
    let l = values.partition_point(|p| p.0 <= start);
    let r = values.partition_point(|p| p.0 < end);
    if l == values.len() || (values[0].0 > end && !op.is_empty()) {
        return vec![];
    }
    let boundary = |i: usize, at: i64| {
        if i == 0 {
            return values[0].1;
        }
        let (t, mut a) = values[i - 1];
        if i == values.len() || t == at {
            return a;
        }
        let (u, b) = values[i];
        if u == at {
            return b;
        }
        if !smooth {
            return a;
        }
        if b < a && matches!(op, "rate" | "increase") {
            a = 0.
        }
        a + (b - a) * (at - t) as f64 / (u - t) as f64
    };
    let mut points = Vec::with_capacity(r.saturating_sub(l) + 2);
    points.push((start, boundary(l, start)));
    points.extend_from_slice(values.get(l..r).unwrap_or_default());
    points.push((end, boundary(r, end)));
    points
}

#[cfg(test)]
mod tests {
    #[test]
    fn an_empty_window_at_a_sample_reads_its_boundaries() {
        let values = [(0, 1.), (5, 2.), (10, 3.)];
        let points = super::boundaries(&values, 5, 5, true, "rate");
        assert_eq!(points, [(5, 2.), (5, 2.)]);
    }
}
