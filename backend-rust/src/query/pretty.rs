//! Prometheus' printer.go and prettier.go over promql-parser's tree: what format_query answers.
use super::*;
use parser::{AtModifier, LabelModifier, Offset, VectorMatchCardinality};

const MAX_LINE: usize = 100;

fn indent(level: usize) -> String {
    "  ".repeat(level)
}

// model.Duration's String: whole milliseconds, years and weeks only when exact.
fn duration(d: &Duration) -> String {
    let mut ms = d.as_millis();
    if ms == 0 {
        return "0s".into();
    }
    let mut out = String::new();
    for (unit, size, exact) in [
        ("y", 365 * 86_400_000, true),
        ("w", 7 * 86_400_000, true),
        ("d", 86_400_000, false),
        ("h", 3_600_000, false),
        ("m", 60_000, false),
        ("s", 1000, false),
        ("ms", 1, false),
    ] {
        if exact && !ms.is_multiple_of(size) {
            continue;
        }
        if ms >= size {
            out += &format!("{}{unit}", ms / size);
            ms %= size;
        }
    }
    out
}

fn number(x: f64) -> String {
    match x {
        x if x.is_nan() => "NaN".into(),
        f64::INFINITY => "+Inf".into(),
        f64::NEG_INFINITY => "-Inf".into(),
        x => x.to_string(),
    }
}

fn label(name: &str) -> String {
    let legacy = name
        .chars()
        .enumerate()
        .all(|(i, c)| c == '_' || c.is_ascii_alphabetic() || (i > 0 && c.is_ascii_digit()));
    if legacy && !name.is_empty() {
        name.into()
    } else {
        params::quote(name.as_bytes())
    }
}

fn labels(names: &[String]) -> String {
    names
        .iter()
        .map(|n| label(n))
        .collect::<Vec<_>>()
        .join(", ")
}

fn at(at: &Option<AtModifier>) -> String {
    match at {
        None => String::new(),
        Some(AtModifier::Start) => " @ start()".into(),
        Some(AtModifier::End) => " @ end()".into(),
        Some(AtModifier::At(t)) => {
            let ms = match t.duration_since(std::time::UNIX_EPOCH) {
                Ok(d) => d.as_millis() as f64,
                Err(e) => -(e.duration().as_millis() as f64),
            };
            format!(" @ {:.3}", ms / 1000.)
        }
    }
}

fn offset(offset: &Option<Offset>) -> String {
    match offset {
        Some(Offset::Pos(d)) if !d.is_zero() => format!(" offset {}", duration(d)),
        // Go negates i64::MIN, which stays negative, so it prints two signs.
        Some(Offset::Neg(d)) if d.as_millis() == modifiers::NAN_OFFSET_MS as u128 => {
            " offset --106751d23h47m16s854ms".into()
        }
        Some(Offset::Neg(d)) if !d.is_zero() => format!(" offset -{}", duration(d)),
        _ => String::new(),
    }
}

fn selector(v: &parser::VectorSelector, with_modifiers: bool) -> String {
    let mut matchers: Vec<String> = v
        .matchers
        .matchers
        .iter()
        .filter(|m| {
            !(m.name == "__name__"
                && matches!(m.op, promql_parser::label::MatchOp::Equal)
                && v.name.as_deref() == Some(m.value.as_str())
                && !m.value.is_empty())
        })
        .map(|m| {
            let op = match m.op {
                promql_parser::label::MatchOp::Equal => "=",
                promql_parser::label::MatchOp::NotEqual => "!=",
                promql_parser::label::MatchOp::Re(_) => "=~",
                promql_parser::label::MatchOp::NotRe(_) => "!~",
            };
            format!(
                "{}{op}{}",
                label(&m.name),
                params::quote(m.value.as_bytes())
            )
        })
        .collect();
    matchers.sort();
    let mut out = v.name.clone().unwrap_or_default();
    if !matchers.is_empty() {
        out += &format!("{{{}}}", matchers.join(","));
    }
    if with_modifiers {
        out += &at(&v.at);
        out += &offset(&v.offset);
    }
    out
}

fn matrix(m: &parser::MatrixSelector, extension: &str) -> String {
    format!(
        "{}[{}]{extension}{}{}",
        selector(&m.vs, false),
        duration(&m.range),
        at(&m.vs.at),
        offset(&m.vs.offset)
    )
}

fn aggregate_op(a: &parser::AggregateExpr) -> String {
    let mut out = a.op.to_string();
    match &a.modifier {
        Some(LabelModifier::Exclude(l)) => out += &format!(" without ({}) ", labels(&l.labels)),
        Some(LabelModifier::Include(l)) if !l.labels.is_empty() => {
            out += &format!(" by ({}) ", labels(&l.labels))
        }
        _ => {}
    }
    out
}

fn binary_op(b: &parser::BinaryExpr) -> String {
    let mut out = b.op.to_string();
    let Some(m) = &b.modifier else {
        return out;
    };
    if m.return_bool {
        out += " bool";
    }
    let grouped = matches!(
        m.card,
        VectorMatchCardinality::ManyToOne(_) | VectorMatchCardinality::OneToMany(_)
    );
    let on = matches!(m.matching, Some(LabelModifier::Include(_)));
    let matching = m
        .matching
        .as_ref()
        .map(|l| l.labels().labels.clone())
        .unwrap_or_default();
    if !matching.is_empty() || on || grouped {
        out += &format!(
            " {} ({})",
            if on { "on" } else { "ignoring" },
            labels(&matching)
        );
    }
    match &m.card {
        VectorMatchCardinality::ManyToOne(l) => {
            out += &format!(" group_left ({})", labels(&l.labels))
        }
        VectorMatchCardinality::OneToMany(l) => {
            out += &format!(" group_right ({})", labels(&l.labels))
        }
        _ => {}
    }
    out
}

fn subquery_suffix(s: &parser::SubqueryExpr) -> String {
    let step = s
        .step
        .as_ref()
        .filter(|d| !d.is_zero())
        .map(duration)
        .unwrap_or_default();
    format!(
        "[{}:{step}]{}{}",
        duration(&s.range),
        at(&s.at),
        offset(&s.offset)
    )
}

/// Go's Node.String().
pub fn string(e: &Expr) -> String {
    match e {
        Expr::Aggregate(a) => {
            let param = a
                .param
                .as_ref()
                .map(|p| string(p) + ", ")
                .unwrap_or_default();
            format!("{}({param}{})", aggregate_op(a), string(&a.expr))
        }
        Expr::Unary(u) => format!("-{}", string(&u.expr)),
        Expr::Binary(b) => format!("{} {} {}", string(&b.lhs), binary_op(b), string(&b.rhs)),
        Expr::Paren(p) => format!("({})", string(&p.expr)),
        Expr::Subquery(s) => string(&s.expr) + &subquery_suffix(s),
        Expr::NumberLiteral(n) => number(n.val),
        Expr::StringLiteral(s) => params::quote(s.val.as_bytes()),
        Expr::VectorSelector(v) => selector(v, true),
        Expr::MatrixSelector(m) => matrix(m, ""),
        Expr::Call(c) => format!(
            "{}({})",
            c.func.name,
            c.args
                .args
                .iter()
                .map(|a| string(a))
                .collect::<Vec<_>>()
                .join(", ")
        ),
        Expr::Extension(_) => match modifiers::extended(e) {
            Some(x) => matrix(
                &x.selector,
                if x.smooth { " smoothed" } else { " anchored" },
            ),
            None => e.to_string(),
        },
    }
}

/// Go's Node.Pretty(level): a node longer than a line is split over lines, indented by level.
pub fn pretty(e: &Expr, level: usize) -> String {
    let whole = string(e);
    let pad = indent(level);
    if whole.len() <= MAX_LINE {
        return match e {
            Expr::Subquery(_) => whole,
            _ => pad + &whole,
        };
    }
    match e {
        Expr::Aggregate(a) => {
            let param = a
                .param
                .as_ref()
                .map(|p| pretty(p, level + 1) + ",\n")
                .unwrap_or_default();
            format!(
                "{pad}{}(\n{param}{}\n{pad})",
                aggregate_op(a),
                pretty(&a.expr, level + 1)
            )
        }
        Expr::Binary(b) => format!(
            "{}\n{pad}{}\n{}",
            pretty(&b.lhs, level + 1),
            binary_op(b),
            pretty(&b.rhs, level + 1)
        ),
        Expr::Call(c) => {
            let args = c.args.args.iter().map(|a| pretty(a, level + 1));
            format!(
                "{pad}{}(\n{}\n{pad})",
                c.func.name,
                args.collect::<Vec<_>>().join(",\n")
            )
        }
        Expr::Paren(p) => format!("{pad}(\n{}\n{pad})", pretty(&p.expr, level + 1)),
        Expr::Subquery(s) => pretty(&s.expr, level) + &subquery_suffix(s),
        Expr::Unary(u) => format!("{pad}-{}", pretty(&u.expr, level).trim()),
        _ => pad + &whole,
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn prints_like_prometheus() {
        for (query, printed) in [
            ("temp[0.0001]", "temp[0s]"),
            ("vector(Inf)", "vector(+Inf)"),
            (
                "sum by(b,a)(rate(x{z=\"1\",a=~\"x.*\"}[90s] offset 1h))",
                "sum by (b, a) (rate(x{a=~\"x.*\",z=\"1\"}[1m30s] offset 1h))",
            ),
            ("a + on(b) group_left(c) d", "a + on (b) group_left (c) d"),
            ("x and on() y", "x and on () y"),
            (
                "max_over_time(x[5m:1m] offset 1w)",
                "max_over_time(x[5m:1m] offset 1w)",
            ),
            ("x @ 1700000000", "x @ 1700000000.000"),
        ] {
            let expr = super::super::parse_expr(query).unwrap();
            assert_eq!(super::pretty(&expr, 0), printed, "{query}");
        }
        let long = format!(
            "sum(rate({}[5m])) / sum(rate({}[5m]))",
            "a".repeat(60),
            "b".repeat(60)
        );
        let expr = super::super::parse_expr(&long).unwrap();
        assert_eq!(
            super::pretty(&expr, 0),
            format!(
                "  sum(rate({}[5m]))\n/\n  sum(rate({}[5m]))",
                "a".repeat(60),
                "b".repeat(60)
            )
        );
    }
}
