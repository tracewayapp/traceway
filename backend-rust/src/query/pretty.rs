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

fn selector(v: &parser::VectorSelector, with_modifiers: bool, raw: Option<&[Vec<u8>]>) -> String {
    let written: Vec<_> = v
        .matchers
        .matchers
        .iter()
        .filter(|m| {
            !(m.name == "__name__"
                && matches!(m.op, promql_parser::label::MatchOp::Equal)
                && v.name.as_deref() == Some(m.value.as_str())
                && !m.value.is_empty())
        })
        .collect();
    // Go keeps a value's bytes as written, where promql-parser reads "\xff" as U+00FF.
    let raw = raw.filter(|r| r.len() == written.len());
    let mut matchers: Vec<String> = written
        .iter()
        .enumerate()
        .map(|(i, m)| {
            let value = raw.map_or(m.value.as_bytes(), |r| &r[i]);
            let op = match m.op {
                promql_parser::label::MatchOp::Equal => "=",
                promql_parser::label::MatchOp::NotEqual => "!=",
                promql_parser::label::MatchOp::Re(_) => "=~",
                promql_parser::label::MatchOp::NotRe(_) => "!~",
            };
            format!("{}{op}{}", label(&m.name), params::quote(value))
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

fn matrix(m: &parser::MatrixSelector, extension: &str, raw: Option<&[Vec<u8>]>) -> String {
    format!(
        "{}[{}]{extension}{}{}",
        selector(&m.vs, false, raw),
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

/// What Go's tree has at a node and promql-parser's lost, found from Go's parser port.
#[derive(Default)]
struct Hint {
    pluses: usize,
    number: Option<String>,
    string: Option<Vec<u8>>,
    values: Option<Vec<Vec<u8>>>,
}

/// Prints a promql-parser tree as Go prints the same query's tree.
pub struct Printer {
    hints: std::collections::HashMap<usize, Hint>,
}

pub fn key(e: &Expr) -> usize {
    e as *const Expr as usize
}

impl Printer {
    pub fn new(expr: &Expr, query: &str) -> Self {
        let mut hints = std::collections::HashMap::new();
        if let Some(marks) = promql::marks(query) {
            let mut marks = marks.into_iter().peekable();
            if annotate(expr, &mut marks, &mut hints).is_none() || marks.next().is_some() {
                hints.clear();
            }
        }
        Printer { hints }
    }

    fn hint(&self, e: &Expr) -> Option<&Hint> {
        self.hints.get(&key(e))
    }

    fn values(&self, e: &Expr) -> Option<&[Vec<u8>]> {
        self.hint(e).and_then(|h| h.values.as_deref())
    }

    fn number(&self, e: &Expr, val: f64) -> String {
        let text = self.hint(e).and_then(|h| h.number.as_deref()).unwrap_or("");
        let digits = text.trim_start_matches(['+', '-', ' ', '\t', '\n', '\r']);
        let unit = digits.ends_with(['s', 'm', 'h', 'd', 'w', 'y'])
            && !digits.starts_with("0x")
            && !digits.starts_with("0X");
        if !unit {
            return number(val);
        }
        let ms = |v: f64| Duration::from_nanos((v * 1e9) as u64);
        if val < 0. {
            format!("-{}", duration(&ms(-val)))
        } else {
            duration(&ms(val))
        }
    }

    /// Go's Node.String().
    pub fn string(&self, e: &Expr) -> String {
        let pluses = self.hint(e).map_or(0, |h| h.pluses);
        "+".repeat(pluses) + &self.bare(e)
    }

    fn bare(&self, e: &Expr) -> String {
        match e {
            Expr::Aggregate(a) => {
                let param = a
                    .param
                    .as_ref()
                    .map(|p| self.string(p) + ", ")
                    .unwrap_or_default();
                format!("{}({param}{})", aggregate_op(a), self.string(&a.expr))
            }
            Expr::Unary(u) => format!("-{}", self.string(&u.expr)),
            Expr::Binary(b) => format!(
                "{} {} {}",
                self.string(&b.lhs),
                binary_op(b),
                self.string(&b.rhs)
            ),
            Expr::Paren(p) => format!("({})", self.string(&p.expr)),
            Expr::Subquery(s) => self.string(&s.expr) + &subquery_suffix(s),
            Expr::NumberLiteral(n) => self.number(e, n.val),
            Expr::StringLiteral(s) => match self.hint(e).and_then(|h| h.string.as_deref()) {
                Some(bytes) => params::quote(bytes),
                None => params::quote(s.val.as_bytes()),
            },
            Expr::VectorSelector(v) => selector(v, true, self.values(e)),
            Expr::MatrixSelector(m) => matrix(m, "", self.values(e)),
            Expr::Call(c) => format!(
                "{}({})",
                c.func.name,
                c.args
                    .args
                    .iter()
                    .map(|a| self.string(a))
                    .collect::<Vec<_>>()
                    .join(", ")
            ),
            Expr::Extension(_) => match modifiers::extended(e) {
                Some(x) => matrix(
                    &x.selector,
                    if x.smooth { " smoothed" } else { " anchored" },
                    self.values(e),
                ),
                None => e.to_string(),
            },
        }
    }

    /// Where each node starts in `string(e)`, printed from `at`, in the order the engine evaluates
    /// them. Returns where the node ends.
    pub fn starts(&self, e: &Expr, at: usize, out: &mut Vec<(usize, usize)>) -> usize {
        let from = at + self.hint(e).map_or(0, |h| h.pluses);
        let end = match e {
            Expr::Aggregate(a) => {
                let mut inner = from + aggregate_op(a).len() + 1;
                if let Some(p) = &a.param {
                    inner = self.starts(p, inner, out) + 2
                }
                self.starts(&a.expr, inner, out) + 1
            }
            Expr::Unary(u) => self.starts(&u.expr, from + 1, out),
            Expr::Paren(p) => self.starts(&p.expr, from + 1, out) + 1,
            Expr::Binary(b) => {
                let lhs = self.starts(&b.lhs, from, out);
                self.starts(&b.rhs, lhs + binary_op(b).len() + 2, out)
            }
            Expr::Subquery(s) => self.starts(&s.expr, from, out) + subquery_suffix(s).len(),
            Expr::Call(c) => {
                let mut end = from + c.func.name.len() + 1;
                for (i, a) in c.args.args.iter().enumerate() {
                    end = self.starts(a, if i > 0 { end + 2 } else { end }, out)
                }
                end + 1
            }
            _ => from + self.bare(e).len(),
        };
        out.push((key(e), from));
        end
    }

    /// Go's Node.Pretty(level): a node longer than a line is split over lines, indented by level.
    pub fn pretty(&self, e: &Expr, level: usize) -> String {
        let pluses = self.hint(e).map_or(0, |h| h.pluses);
        if pluses > 0 {
            // Go's UnaryExpr.Pretty: the operator, then the operand's own lines unindented.
            return format!(
                "{}{}{}",
                indent(level),
                "+".repeat(pluses),
                self.split(e, level).trim()
            );
        }
        self.split(e, level)
    }

    fn split(&self, e: &Expr, level: usize) -> String {
        let whole = self.bare(e);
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
                    .map(|p| self.pretty(p, level + 1) + ",\n")
                    .unwrap_or_default();
                format!(
                    "{pad}{}(\n{param}{}\n{pad})",
                    aggregate_op(a),
                    self.pretty(&a.expr, level + 1)
                )
            }
            Expr::Binary(b) => format!(
                "{}\n{pad}{}\n{}",
                self.pretty(&b.lhs, level + 1),
                binary_op(b),
                self.pretty(&b.rhs, level + 1)
            ),
            Expr::Call(c) => {
                let args = c.args.args.iter().map(|a| self.pretty(a, level + 1));
                format!(
                    "{pad}{}(\n{}\n{pad})",
                    c.func.name,
                    args.collect::<Vec<_>>().join(",\n")
                )
            }
            Expr::Paren(p) => format!("{pad}(\n{}\n{pad})", self.pretty(&p.expr, level + 1)),
            Expr::Subquery(s) => self.pretty(&s.expr, level) + &subquery_suffix(s),
            Expr::Unary(u) => format!("{pad}-{}", self.pretty(&u.expr, level).trim()),
            _ => pad + &whole,
        }
    }
}

/// Matches Go's tree, through its marks, to promql-parser's node by node.
fn annotate(
    e: &Expr,
    marks: &mut std::iter::Peekable<std::vec::IntoIter<promql::Mark>>,
    hints: &mut std::collections::HashMap<usize, Hint>,
) -> Option<()> {
    use promql::Mark;
    let mut hint = Hint::default();
    // promql-parser keeps only unary minus.
    while matches!(marks.peek(), Some(Mark::Unary(b'+'))) {
        marks.next();
        hint.pluses += 1;
    }
    match (e, marks.next()?) {
        (Expr::NumberLiteral(_), Mark::Number(text)) => hint.number = Some(text),
        (Expr::StringLiteral(_), Mark::Str(bytes)) => hint.string = Some(bytes),
        (Expr::Unary(u), Mark::Unary(b'-')) => annotate(&u.expr, marks, hints)?,
        (Expr::Paren(p), Mark::Node) => annotate(&p.expr, marks, hints)?,
        (Expr::Subquery(s), Mark::Node) => annotate(&s.expr, marks, hints)?,
        (Expr::Aggregate(a), Mark::Node) => {
            if let Some(p) = &a.param {
                annotate(p, marks, hints)?
            }
            annotate(&a.expr, marks, hints)?
        }
        (Expr::Binary(b), Mark::Node) => {
            annotate(&b.lhs, marks, hints)?;
            annotate(&b.rhs, marks, hints)?
        }
        (Expr::Call(c), Mark::Node) => {
            for a in &c.args.args {
                annotate(a, marks, hints)?
            }
        }
        (
            Expr::VectorSelector(_) | Expr::MatrixSelector(_) | Expr::Extension(_),
            Mark::Selector(values),
        ) => hint.values = Some(values),
        _ => return None,
    }
    hints.insert(key(e), hint);
    Some(())
}

/// format_query's answer: Go's Pretty(0) of the query's tree.
pub fn format(expr: &Expr, query: &str) -> String {
    Printer::new(expr, query).pretty(expr, 0)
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
            ("+temp", "+temp"),
            ("+-temp", "+-temp"),
            ("offset - 1m", "offset - 1m"),
            ("x offset 1m > -1h30m", "x offset 1m > -1h30m"),
            ("count_values(\"\\xff\", x)", "count_values(\"\\xff\", x)"),
            ("+1", "1"),
        ] {
            let expr = super::super::parse_expr(query).unwrap();
            assert_eq!(super::format(&expr, query), printed, "{query}");
        }
        let long = format!(
            "sum(rate({}[5m])) / sum(rate({}[5m]))",
            "a".repeat(60),
            "b".repeat(60)
        );
        let expr = super::super::parse_expr(&long).unwrap();
        assert_eq!(
            super::format(&expr, &long),
            format!(
                "  sum(rate({}[5m]))\n/\n  sum(rate({}[5m]))",
                "a".repeat(60),
                "b".repeat(60)
            )
        );
    }
}
