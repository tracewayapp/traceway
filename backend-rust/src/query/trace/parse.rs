use super::*;

const SPANSET_AGGREGATES: [&str; 5] = ["count", "avg", "min", "max", "sum"];
const METRICS_FUNCTIONS: [&str; 9] = [
    "rate",
    "count_over_time",
    "min_over_time",
    "max_over_time",
    "avg_over_time",
    "sum_over_time",
    "quantile_over_time",
    "histogram_over_time",
    "compare",
];
const SECOND_STAGE_FUNCTIONS: [&str; 2] = ["topk", "bottomk"];
pub(super) const COMPARISON_OPS: [&str; 8] = ["=", "!=", "<", "<=", ">", ">=", "=~", "!~"];

fn static_keyword(word: &str) -> Option<Value> {
    Some(match word {
        "true" => Value::bool(true),
        "false" => Value::bool(false),
        "nil" => Value::default(),
        "unset" => Value::of(Kind::Status, 0),
        "ok" => Value::of(Kind::Status, 1),
        "error" => Value::of(Kind::Status, 2),
        "unspecified" => Value::of(Kind::SpanKind, 0),
        "internal" => Value::of(Kind::SpanKind, 1),
        "server" => Value::of(Kind::SpanKind, 2),
        "client" => Value::of(Kind::SpanKind, 3),
        "producer" => Value::of(Kind::SpanKind, 4),
        "consumer" => Value::of(Kind::SpanKind, 5),
        _ => return None,
    })
}

/// Reads a TraceQL query, refusing what the evaluator cannot run.
pub fn parse(query: &str) -> Result<Query, Error> {
    if query.len() > MAX_QUERY_LENGTH {
        return Err(bad_data(format!(
            "the query is {} bytes long; a query may be at most {MAX_QUERY_LENGTH}",
            query.len()
        )));
    }
    let tokens = lex(query).map_err(bad_data)?;
    Parser { tokens, pos: 0 }.query().map_err(bad_data)
}

struct Parser {
    tokens: Vec<Token>,
    pos: usize,
}

fn error(t: &Token, message: impl std::fmt::Display) -> String {
    if t.kind == Tok::Eof {
        return format!("parse error at the end of the query: {message}");
    }
    format!(
        "parse error at position {} near {}: {message}",
        t.pos,
        go_quote(&t.text)
    )
}

impl Parser {
    fn peek(&self) -> &Token {
        &self.tokens[self.pos]
    }

    fn peek_at(&self, n: usize) -> &Token {
        self.tokens
            .get(self.pos + n)
            .unwrap_or(&self.tokens[self.tokens.len() - 1])
    }

    fn next(&mut self) -> Token {
        let t = self.tokens[self.pos].clone();
        if t.kind != Tok::Eof {
            self.pos += 1;
        }
        t
    }

    fn expect(&mut self, op: &str) -> Res<()> {
        let t = self.next();
        if !t.is(op) {
            return Err(error(&t, format!("expected {}", go_quote(op))));
        }
        Ok(())
    }

    fn follows(&self, functions: &[&str]) -> bool {
        let t = self.peek_at(1);
        self.peek().is("|") && t.kind == Tok::Ident && functions.contains(&t.text.as_str())
    }

    fn query(mut self) -> Res<Query> {
        if self.peek().kind == Tok::Eof {
            return Err("the query is empty".into());
        }
        let mut q = Query {
            pipeline: self.pipeline()?,
            ..Query::default()
        };
        if self.follows(&METRICS_FUNCTIONS) {
            self.next();
            let metrics = self.metrics()?;
            if self.follows(&SECOND_STAGE_FUNCTIONS) {
                if metrics.func == "compare" {
                    let t = self.peek_at(1);
                    return Err(error(
                        t,
                        format!(
                            "compare() keeps its own top values per attribute and takes no {}",
                            t.text
                        ),
                    ));
                }
                self.next();
                q.second = Some(self.second_stage()?);
            }
            q.metrics = Some(metrics);
        }
        if self.peek().is_ident("with") {
            self.skip_hints()?;
        }
        let t = self.peek();
        if t.kind != Tok::Eof {
            return Err(error(t, format!("unexpected {}", go_quote(&t.text))));
        }
        Ok(q)
    }

    /// Reads with(key=value, ...): hints for Tempo's planner, which have no
    /// meaning here.
    fn skip_hints(&mut self) -> Res<()> {
        self.next();
        self.expect("(")?;
        while !self.peek().is(")") {
            let t = self.next();
            if t.kind != Tok::Ident {
                return Err(error(&t, "expected a hint name"));
            }
            self.expect("=")?;
            let t = self.next();
            if t.kind == Tok::Eof || t.kind == Tok::Op {
                return Err(error(&t, "expected a hint value"));
            }
            if !self.peek().is(",") {
                break;
            }
            self.next();
        }
        self.expect(")")
    }

    fn at_pipeline_end(&self) -> bool {
        let t = self.peek();
        t.kind == Tok::Eof
            || t.is(")")
            || t.is_ident("with")
            || self.follows(&METRICS_FUNCTIONS)
            || self.follows(&SECOND_STAGE_FUNCTIONS)
    }

    fn pipeline(&mut self) -> Res<Pipeline> {
        let mut stages = vec![self.stage(true)?];
        while !self.at_pipeline_end() {
            let t = self.peek();
            if !t.is("|") {
                return Err(error(t, "expected | between pipeline stages"));
            }
            self.next();
            stages.push(self.stage(false)?);
        }
        Ok(Pipeline { stages })
    }

    fn stage(&mut self, first: bool) -> Res<Stage> {
        let t = self.peek().clone();
        if first && !self.starts_spanset() {
            return Err(error(
                &t,
                "a query starts with a spanset filter such as { }",
            ));
        }
        if t.is_ident("by") {
            self.next();
            self.expect("(")?;
            let e = self.field()?;
            self.expect(")")?;
            return Ok(Stage::Group(e));
        }
        if t.is_ident("select") {
            self.next();
            self.attribute_list()?;
            return Ok(Stage::Select);
        }
        if t.is_ident("coalesce") {
            self.next();
            self.expect("(")?;
            self.expect(")")?;
            return Ok(Stage::Coalesce);
        }
        if self.starts_spanset() {
            return Ok(Stage::Spanset(self.spanset()?));
        }
        let l = self.scalar()?;
        let op = self.next();
        if op.kind != Tok::Op
            || !COMPARISON_OPS.contains(&op.text.as_str())
            || op.text == "=~"
            || op.text == "!~"
        {
            return Err(error(&op, "expected a comparison after the aggregate"));
        }
        let r = self.scalar()?;
        Ok(Stage::ScalarFilter { op: op.text, l, r })
    }

    fn starts_spanset(&self) -> bool {
        let mut i = 0;
        while self.peek_at(i).is("(") && self.pos + i < self.tokens.len() {
            i += 1;
        }
        self.peek_at(i).is("{")
    }

    fn spanset(&mut self) -> Res<Spanset> {
        let mut l = self.spanset_structural()?;
        while self.peek().is("&&") || self.peek().is("||") {
            let op = self.next().text;
            let r = self.spanset_structural()?;
            l = Spanset::Op {
                op,
                l: Box::new(l),
                r: Box::new(r),
            };
        }
        Ok(l)
    }

    fn spanset_structural(&mut self) -> Res<Spanset> {
        let mut l = self.spanset_primary()?;
        loop {
            let t = self.peek();
            if t.kind != Tok::Op || reverse_relation(relation_base(&t.text)).is_empty() {
                return Ok(l);
            }
            let op = self.next().text;
            let r = self.spanset_primary()?;
            l = Spanset::Op {
                op,
                l: Box::new(l),
                r: Box::new(r),
            };
        }
    }

    fn spanset_primary(&mut self) -> Res<Spanset> {
        let t = self.next();
        if t.is("{") {
            if self.peek().is("}") {
                self.next();
                return Ok(Spanset::Filter(Filter::default()));
            }
            let cond = self.field()?;
            self.expect("}")?;
            let (mut events, mut links) = (false, false);
            walk_attributes(&cond, &mut |a| {
                events |= a.event();
                links |= a.link();
            });
            return Ok(Spanset::Filter(Filter {
                cond: Some(cond),
                events,
                links,
            }));
        }
        if t.is("(") {
            let mut pipeline = self.pipeline()?;
            self.expect(")")?;
            if let [Stage::Spanset(_)] = pipeline.stages.as_slice()
                && let Some(Stage::Spanset(e)) = pipeline.stages.pop()
            {
                return Ok(e);
            }
            return Ok(Spanset::Pipeline(pipeline));
        }
        Err(error(&t, "expected a spanset filter { ... }"))
    }

    fn field(&mut self) -> Res<Expr> {
        let mut l = self.comparison()?;
        while self.peek().is("&&") || self.peek().is("||") {
            let op = self.next().text;
            let r = self.comparison()?;
            l = Binary::expr(&op, l, r);
        }
        Ok(l)
    }

    fn comparison(&mut self) -> Res<Expr> {
        let mut l = self.additive()?;
        let t = self.peek().clone();
        if t.kind != Tok::Op || !COMPARISON_OPS.contains(&t.text.as_str()) {
            return Ok(l);
        }
        self.next();
        let mut r = self.additive()?;
        // Normalize the literal once so SQL and the evaluator compare the same ID.
        if (t.is("=") || t.is("!="))
            && let (Expr::Attr(a), Expr::Static(v)) | (Expr::Static(v), Expr::Attr(a)) =
                (&mut l, &mut r)
            && a.intrinsic == Intrinsic::TraceId
            && v.k == Kind::String
        {
            v.s = normalize_trace_id(&v.s);
        }
        let mut re = None;
        if t.text == "=~" || t.text == "!~" {
            let Expr::Static(Value {
                k: Kind::String, s, ..
            }) = &r
            else {
                return Err(error(
                    &t,
                    format!("{} takes a string regular expression on its right", t.text),
                ));
            };
            re = Some(go_regex(s).map_err(|e| {
                error(
                    &t,
                    format!("invalid regular expression {}: {e}", go_quote(s)),
                )
            })?);
        }
        Ok(Expr::Binary(Box::new(Binary {
            op: t.text,
            l,
            r,
            re,
        })))
    }

    fn additive(&mut self) -> Res<Expr> {
        let mut l = self.multiplicative()?;
        while self.peek().is("+") || self.peek().is("-") {
            let op = self.next().text;
            let r = self.multiplicative()?;
            l = Binary::expr(&op, l, r);
        }
        Ok(l)
    }

    fn multiplicative(&mut self) -> Res<Expr> {
        let mut l = self.power()?;
        while self.peek().is("*") || self.peek().is("/") || self.peek().is("%") {
            let op = self.next().text;
            let r = self.power()?;
            l = Binary::expr(&op, l, r);
        }
        Ok(l)
    }

    fn power(&mut self) -> Res<Expr> {
        let l = self.unary()?;
        if !self.peek().is("^") {
            return Ok(l);
        }
        self.next();
        let r = self.power()?;
        Ok(Binary::expr("^", l, r))
    }

    fn unary(&mut self) -> Res<Expr> {
        let t = self.peek().clone();
        if !t.is("!") && !t.is("-") {
            return self.field_primary();
        }
        self.next();
        if t.is("-") && self.peek().kind == Tok::MinMagnitude {
            self.next();
            return Ok(Expr::Static(Value::int(i64::MIN)));
        }
        let e = self.unary()?;
        if t.text == "-"
            && let Expr::Static(v) = &e
        {
            let mut v = v.clone();
            match v.k {
                Kind::Int | Kind::Duration => {
                    if v.i == i64::MIN {
                        return Err(error(&t, "integer out of range"));
                    }
                    v.i = -v.i;
                    return Ok(Expr::Static(v));
                }
                Kind::Float => {
                    v.f = -v.f;
                    return Ok(Expr::Static(v));
                }
                _ => {}
            }
        }
        Ok(Expr::Unary {
            op: t.text,
            e: Box::new(e),
        })
    }

    fn field_primary(&mut self) -> Res<Expr> {
        let t = self.next();
        match t.kind {
            Tok::Op if t.text == "(" => {
                let e = self.field()?;
                self.expect(")")?;
                Ok(e)
            }
            Tok::Str => Ok(Expr::Static(Value::string(t.str))),
            Tok::Int => Ok(Expr::Static(Value::int(t.i))),
            Tok::Float => Ok(Expr::Static(Value::float(t.f))),
            Tok::Duration => Ok(Expr::Static(Value::duration(t.i))),
            Tok::Attr => Ok(Expr::Attr(attribute(&t)?)),
            Tok::Ident => {
                if let Some(v) = static_keyword(&t.text) {
                    return Ok(Expr::Static(v));
                }
                let intrinsic = bare_intrinsic(&t.text);
                if intrinsic != Intrinsic::None {
                    return Ok(Expr::Attr(Attribute {
                        scope: String::new(),
                        name: t.text.clone(),
                        intrinsic,
                        text: t.text,
                    }));
                }
                Err(error(
                    &t,
                    format!(
                        "unknown identifier; an attribute is written with its scope, such as span.{} or .{}",
                        t.text, t.text
                    ),
                ))
            }
            _ => Err(error(&t, "expected a value or an attribute")),
        }
    }

    fn scalar(&mut self) -> Res<Expr> {
        let mut l = self.scalar_product()?;
        while self.peek().is("+") || self.peek().is("-") {
            let op = self.next().text;
            let r = self.scalar_product()?;
            l = Binary::expr(&op, l, r);
        }
        Ok(l)
    }

    fn scalar_product(&mut self) -> Res<Expr> {
        let mut l = self.scalar_term()?;
        while self.peek().is("*") || self.peek().is("/") {
            let op = self.next().text;
            let r = self.scalar_term()?;
            l = Binary::expr(&op, l, r);
        }
        Ok(l)
    }

    fn scalar_term(&mut self) -> Res<Expr> {
        let t = self.next();
        match t.kind {
            Tok::Ident if SPANSET_AGGREGATES.contains(&t.text.as_str()) => {
                self.expect("(")?;
                let mut e = None;
                if t.text != "count" {
                    e = Some(Box::new(self.field()?));
                }
                self.expect(")")?;
                return Ok(Expr::Aggregate { func: t.text, e });
            }
            Tok::Int => return Ok(Expr::Static(Value::int(t.i))),
            Tok::Float => return Ok(Expr::Static(Value::float(t.f))),
            Tok::Duration => return Ok(Expr::Static(Value::duration(t.i))),
            _ => {}
        }
        if t.is("-") {
            if self.peek().kind == Tok::MinMagnitude {
                self.next();
                return Ok(Expr::Static(Value::int(i64::MIN)));
            }
            let e = self.scalar_term()?;
            return Ok(Expr::Unary {
                op: "-".into(),
                e: Box::new(e),
            });
        }
        if t.is("(") {
            let e = self.scalar()?;
            self.expect(")")?;
            return Ok(e);
        }
        Err(error(
            &t,
            "expected a spanset filter, an aggregate such as count() or avg(duration), by(), select() or coalesce()",
        ))
    }

    fn attribute_list(&mut self) -> Res<Vec<Attribute>> {
        self.expect("(")?;
        let mut attrs = Vec::new();
        loop {
            attrs.push(self.attribute_arg()?);
            if !self.peek().is(",") {
                break;
            }
            self.next();
        }
        self.expect(")")?;
        Ok(attrs)
    }

    fn metrics(&mut self) -> Res<MetricsAggregate> {
        let t = self.next();
        let mut m = MetricsAggregate {
            func: t.text.clone(),
            ..MetricsAggregate::default()
        };
        self.expect("(")?;
        match t.text.as_str() {
            "rate" | "count_over_time" => {}
            "compare" => {
                let Spanset::Filter(f) = self.spanset_primary()? else {
                    return Err(error(
                        self.peek(),
                        "compare takes one spanset filter, such as compare({ status = error })",
                    ));
                };
                m.selection = Some(f);
                m.top_n = DEFAULT_COMPARE_TOP_N;
                let mut i = 0;
                while self.peek().is(",") {
                    self.next();
                    let n = self.next();
                    if n.kind != Tok::Int || i > 2 {
                        return Err(error(
                            &n,
                            "compare takes a filter, then optionally the values to keep per attribute and a window's start and end in Unix nanoseconds",
                        ));
                    }
                    match i {
                        0 => {
                            if n.i < 1 || n.i > 1000 {
                                return Err(error(
                                    &n,
                                    "the number of values to keep is between 1 and 1000",
                                ));
                            }
                            m.top_n = n.i as usize;
                        }
                        1 => m.selection_start = n.i,
                        _ => m.selection_end = n.i,
                    }
                    i += 1;
                }
                if i == 2 || m.selection_end < m.selection_start {
                    return Err(error(
                        self.peek(),
                        "compare takes an ordered start and end, or neither",
                    ));
                }
                self.expect(")")?;
                m.has_window = i == 3;
                if self.peek().is_ident("by") {
                    return Err(error(
                        self.peek(),
                        "compare groups by every attribute itself and takes no by()",
                    ));
                }
                return Ok(m);
            }
            _ => {
                let a = self.attribute_arg()?;
                if a.event() || a.link() {
                    return Err(error(
                        &t,
                        "metrics cannot aggregate event or link attributes",
                    ));
                }
                m.attr = Some(a);
                if t.text == "quantile_over_time" {
                    while self.peek().is(",") {
                        self.next();
                        let q = self.next();
                        let v = match q.kind {
                            Tok::Float => q.f,
                            Tok::Int => q.i as f64,
                            _ => return Err(error(&q, "expected a quantile between 0 and 1")),
                        };
                        if !(0.0..=1.0).contains(&v) {
                            return Err(error(&q, "a quantile is between 0 and 1"));
                        }
                        if !m.quantiles.contains(&v) {
                            m.quantiles.push(v);
                        }
                    }
                    if m.quantiles.is_empty() {
                        return Err(error(
                            self.peek(),
                            "quantile_over_time takes at least one quantile, such as quantile_over_time(duration, .9)",
                        ));
                    }
                }
            }
        }
        self.expect(")")?;
        if self.peek().is_ident("by") {
            self.next();
            let attrs = self.attribute_list()?;
            for (i, a) in attrs.iter().enumerate() {
                if a.event() || a.link() {
                    return Err(error(
                        &t,
                        "metrics cannot group by event or link attributes",
                    ));
                }
                if attrs[..i].iter().any(|seen| seen.text == a.text) {
                    return Err(error(
                        &t,
                        format!("duplicate grouping attribute {}", a.text),
                    ));
                }
            }
            m.by = attrs;
        }
        Ok(m)
    }

    fn attribute_arg(&mut self) -> Res<Attribute> {
        let t = self.next();
        if t.kind == Tok::Attr {
            return attribute(&t);
        }
        let intrinsic = bare_intrinsic(&t.text);
        if t.kind == Tok::Ident && intrinsic != Intrinsic::None {
            return Ok(Attribute {
                scope: String::new(),
                name: t.text.clone(),
                intrinsic,
                text: t.text,
            });
        }
        Err(error(
            &t,
            "expected an attribute, such as duration or span.http.response.body.size",
        ))
    }

    fn second_stage(&mut self) -> Res<SecondStage> {
        let t = self.next();
        self.expect("(")?;
        let n = self.next();
        if n.kind != Tok::Int || n.i <= 0 {
            return Err(error(
                &n,
                format!("{} takes a positive whole number", t.text),
            ));
        }
        self.expect(")")?;
        Ok(SecondStage {
            func: t.text,
            n: n.i as usize,
        })
    }
}

fn attribute(t: &Token) -> Res<Attribute> {
    let mut a = Attribute {
        scope: t.scope.clone(),
        name: t.str.clone(),
        intrinsic: Intrinsic::None,
        text: t.text.clone(),
    };
    if t.intrinsic {
        a.intrinsic = scoped_intrinsic(&t.scope, &t.str);
        if a.intrinsic == Intrinsic::None {
            return Err(error(t, format!("unknown intrinsic {}", t.text)));
        }
    }
    Ok(a)
}

pub(super) fn normalize_trace_id(id: &str) -> String {
    id.trim().replace('-', "").to_lowercase()
}

pub(super) fn walk_attributes(e: &Expr, f: &mut impl FnMut(&Attribute)) {
    match e {
        Expr::Binary(b) => {
            walk_attributes(&b.l, f);
            walk_attributes(&b.r, f);
        }
        Expr::Unary { e, .. } => walk_attributes(e, f),
        Expr::Attr(a) => f(a),
        Expr::Aggregate { e: Some(e), .. } => walk_attributes(e, f),
        Expr::Aggregate { e: None, .. } | Expr::Static(_) => {}
    }
}

/// Compiles a pattern as Go's regexp does for a label matcher: anchored at both
/// ends, a dot matching a newline, and \d, \w, \s and \b reading ASCII only. The
/// error is Go's for the common mistakes and the regex crate's own otherwise.
pub(super) fn go_regex(pattern: &str) -> Res<Regex> {
    if let Err(e) = Regex::new(pattern) {
        return Err(format!(
            "error parsing regexp: {}",
            go_regex_error(pattern, &e.to_string())
        ));
    }
    let mut ascii = String::with_capacity(pattern.len() + 8);
    let mut chars = pattern.chars();
    while let Some(c) = chars.next() {
        if c != '\\' {
            ascii.push(c);
            continue;
        }
        match chars.next() {
            Some('d') => ascii.push_str("[0-9]"),
            Some('D') => ascii.push_str("[^0-9]"),
            Some('w') => ascii.push_str("[0-9A-Za-z_]"),
            Some('W') => ascii.push_str("[^0-9A-Za-z_]"),
            Some('s') => ascii.push_str("[\\t\\n\\f\\r ]"),
            Some('S') => ascii.push_str("[^\\t\\n\\f\\r ]"),
            Some('b') => ascii.push_str("(?-u:\\b)"),
            Some(c) => {
                ascii.push('\\');
                ascii.push(c);
            }
            None => ascii.push('\\'),
        }
    }
    Regex::new(&format!("^(?s:{ascii})$")).map_err(|e| {
        format!(
            "error parsing regexp: {}",
            go_regex_error(pattern, &e.to_string())
        )
    })
}

fn go_regex_error(pattern: &str, message: &str) -> String {
    let lines: Vec<&str> = message.lines().collect();
    let reason = lines
        .last()
        .map_or(message, |line| line.strip_prefix("error: ").unwrap_or(line));
    let marked = lines
        .iter()
        .find(|line| line.trim_start().starts_with('^') && line.trim().chars().all(|c| c == '^'))
        .and_then(|line| {
            let start = line
                .chars()
                .take_while(|c| *c == ' ')
                .count()
                .checked_sub(4)?;
            let chars: Vec<char> = pattern.chars().collect();
            let end = (start + line.trim().len()).min(chars.len());
            Some((
                chars.get(start..end)?.iter().collect::<String>(),
                chars.get(start..)?.iter().collect::<String>(),
            ))
        });
    let (at, rest) = marked.unwrap_or_default();
    match reason {
        "unclosed group" => format!("missing closing ): `{pattern}`"),
        "unopened group" => format!("unexpected ): `{pattern}`"),
        "unclosed character class" => format!("missing closing ]: `{rest}`"),
        "repetition operator missing expression" => {
            format!("missing argument to repetition operator: `{at}`")
        }
        "incomplete escape sequence, reached end of pattern prematurely" => {
            "trailing backslash at end of expression: ``".into()
        }
        "unrecognized escape sequence" => format!("invalid escape sequence: `{at}`"),
        "invalid character class range, the start must be <= the end" => {
            format!("invalid character class range: `{at}`")
        }
        _ => reason.to_string(),
    }
}
