use super::*;

/// A span of a trace as a query holds it: its position in the trace, and the
/// event and the link its filter matched on.
#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub struct Bound {
    pub span: usize,
    pub event: Option<usize>,
    pub link: Option<usize>,
}

/// The spans selected together within one trace.
#[derive(Clone, Debug, Default)]
pub struct Selected {
    pub spans: Vec<Bound>,
}

impl Selected {
    /// Every span of a trace, which is what a pipeline starts from.
    pub fn all(t: &Trace) -> Selected {
        Selected {
            spans: (0..t.spans.len())
                .map(|span| Bound {
                    span,
                    ..Bound::default()
                })
                .collect(),
        }
    }
}

/// What an expression is evaluated on: a span, and the event and the link in
/// scope when the expression reads them.
#[derive(Clone, Copy)]
pub(super) struct Scope<'a> {
    pub trace: &'a Trace,
    pub span: &'a Span,
    pub event: Option<&'a pb::span::Event>,
    pub link: Option<&'a pb::span::Link>,
}

/// The last attribute of a key wins, as it does at ingest.
pub(super) fn find_attribute(attrs: &[KeyValue], key: &str) -> Option<Value> {
    if key == DEBUG_IDS_ATTRIBUTE {
        return None;
    }
    attrs
        .iter()
        .rev()
        .find(|kv| kv.key == key)
        .map(|kv| Value::from_any(kv.value.as_ref()))
}

impl<'a> Scope<'a> {
    pub(super) fn span(trace: &'a Trace, span: usize) -> Scope<'a> {
        Scope {
            trace,
            span: &trace.spans[span],
            event: None,
            link: None,
        }
    }

    pub(super) fn bound(trace: &'a Trace, b: Bound) -> Scope<'a> {
        let span = &trace.spans[b.span];
        Scope {
            trace,
            span,
            event: b.event.map(|i| &span.s.events[i]),
            link: b.link.map(|i| &span.s.links[i]),
        }
    }

    pub(super) fn attribute(&self, a: &Attribute) -> Value {
        if a.intrinsic != Intrinsic::None {
            return self.intrinsic(a.intrinsic);
        }
        let s = self.span;
        let found = match a.scope.as_str() {
            "span" => find_attribute(&s.s.attributes, &a.name),
            "resource" => s.resource_attribute(&a.name),
            "event" => self
                .event
                .and_then(|e| find_attribute(&e.attributes, &a.name)),
            "link" => self
                .link
                .and_then(|l| find_attribute(&l.attributes, &a.name)),
            "instrumentation" => s
                .scope
                .as_ref()
                .and_then(|scope| find_attribute(&scope.attributes, &a.name)),
            _ => find_attribute(&s.s.attributes, &a.name).or_else(|| s.resource_attribute(&a.name)),
        };
        found.unwrap_or_default()
    }

    pub(super) fn intrinsic(&self, i: Intrinsic) -> Value {
        let (s, t) = (self.span, self.trace);
        let scope = |f: fn(&InstrumentationScope) -> &String| {
            Value::string(s.scope.as_ref().map(f).cloned().unwrap_or_default())
        };
        match i {
            Intrinsic::Name => Value::string(s.s.name.as_str()),
            Intrinsic::Status => Value::of(
                Kind::Status,
                s.s.status.as_ref().map_or(0, |status| status.code as i64),
            ),
            Intrinsic::StatusMessage => Value::string(
                s.s.status
                    .as_ref()
                    .map_or("", |status| status.message.as_str()),
            ),
            Intrinsic::Kind => Value::of(Kind::SpanKind, s.s.kind as i64),
            Intrinsic::Duration => Value::duration(s.duration()),
            Intrinsic::SpanId => Value::string(s.id.as_str()),
            Intrinsic::ParentId => Value::string(s.parent_id.as_str()),
            Intrinsic::ChildCount => Value::int(s.children),
            Intrinsic::TraceId => Value::string(hex::encode(&s.s.trace_id)),
            Intrinsic::TraceDuration => Value::duration(t.duration()),
            Intrinsic::RootName if t.root.is_some() => Value::string(t.root_name()),
            Intrinsic::RootService if t.root.is_some() => Value::string(t.root_service()),
            Intrinsic::EventName => self
                .event
                .map(|e| Value::string(e.name.as_str()))
                .unwrap_or_default(),
            Intrinsic::EventTimeSinceStart => self
                .event
                .map(|e| Value::duration((e.time_unix_nano as i64).wrapping_sub(s.start() as i64)))
                .unwrap_or_default(),
            Intrinsic::LinkTraceId => self
                .link
                .map(|l| Value::string(hex::encode(&l.trace_id)))
                .unwrap_or_default(),
            Intrinsic::LinkSpanId => self
                .link
                .map(|l| Value::string(hex::encode(&l.span_id)))
                .unwrap_or_default(),
            Intrinsic::NestedSetLeft => Value::int(s.left),
            Intrinsic::NestedSetRight => Value::int(s.right),
            Intrinsic::NestedSetParent => Value::int(s.parent.map_or(-1, |p| t.spans[p].left)),
            Intrinsic::ScopeName => scope(|scope| &scope.name),
            Intrinsic::ScopeVersion => scope(|scope| &scope.version),
            _ => Value::default(),
        }
    }

    pub(super) fn eval(&self, e: &Expr) -> Value {
        let is_true = |v: &Value| v.k == Kind::Bool && v.b;
        match e {
            Expr::Static(v) => v.clone(),
            Expr::Attr(a) => self.attribute(a),
            Expr::Unary { op, e } => {
                let v = self.eval(e);
                if op == "!" {
                    if v.k != Kind::Bool {
                        return Value::default();
                    }
                    return Value::bool(!v.b);
                }
                arithmetic("*", &v, &Value::int(-1))
            }
            Expr::Binary(e) => {
                match e.op.as_str() {
                    "&&" => {
                        if !is_true(&self.eval(&e.l)) {
                            return Value::bool(false);
                        }
                        return Value::bool(is_true(&self.eval(&e.r)));
                    }
                    "||" => {
                        if is_true(&self.eval(&e.l)) {
                            return Value::bool(true);
                        }
                        return Value::bool(is_true(&self.eval(&e.r)));
                    }
                    _ => {}
                }
                let (l, r) = (self.eval(&e.l), self.eval(&e.r));
                let op = e.op.as_str();
                if !COMPARISON_OPS.contains(&op) {
                    return arithmetic(op, &l, &r);
                }
                // nil is only ever a literal: a missing attribute equals nothing else.
                let equality = op == "=" || op == "!=";
                if r.is_nil() && equality && matches!(e.r, Expr::Static(_)) {
                    return Value::bool(l.is_nil() == (op == "="));
                }
                if l.is_nil() && equality && matches!(e.l, Expr::Static(_)) {
                    return Value::bool(r.is_nil() == (op == "="));
                }
                if l.k != Kind::Array && r.k == Kind::Array && op != "=~" && op != "!~" {
                    return Value::bool(compare(mirror(op), &r, &l, e.re.as_ref()));
                }
                Value::bool(compare(op, &l, &r, e.re.as_ref()))
            }
            Expr::Aggregate { .. } => Value::default(),
        }
    }
}

impl Filter {
    /// Checks the condition on a span: on any of its events, or links, when the
    /// condition reads them, and binds the one that matched.
    pub(super) fn matches(&self, ctx: &Ctx, t: &Trace, b: &mut Bound) -> bool {
        let Some(cond) = &self.cond else {
            return true;
        };
        let s = &t.spans[b.span];
        let mut check = |event: Option<usize>, link: Option<usize>| {
            let candidate = Scope {
                trace: t,
                span: s,
                event: event.map(|i| &s.s.events[i]),
                link: link.map(|i| &s.s.links[i]),
            };
            let v = candidate.eval(cond);
            if v.k != Kind::Bool || !v.b {
                return false;
            }
            if event.is_some() {
                b.event = event;
            }
            if link.is_some() {
                b.link = link;
            }
            true
        };
        let mut with_links = |event: Option<usize>| {
            if !self.links || s.s.links.is_empty() {
                return check(event, None);
            }
            (0..s.s.links.len()).any(|l| !ctx.done() && check(event, Some(l)))
        };
        if !self.events || s.s.events.is_empty() {
            return with_links(None);
        }
        (0..s.s.events.len()).any(|e| !ctx.done() && with_links(Some(e)))
    }
}

impl Pipeline {
    pub(super) fn eval(&self, ctx: &Ctx, t: &Trace, input: Vec<Selected>) -> Vec<Selected> {
        let mut sets = input;
        for stage in &self.stages {
            if sets.is_empty() || ctx.done() {
                return Vec::new();
            }
            sets = eval_stage(ctx, t, stage, sets);
        }
        sets
    }
}

fn eval_stage(ctx: &Ctx, t: &Trace, stage: &Stage, sets: Vec<Selected>) -> Vec<Selected> {
    let mut out: Vec<Selected> = Vec::new();
    match stage {
        Stage::Spanset(e) => {
            for set in &sets {
                let spans = eval_spanset(ctx, t, e, set);
                if !spans.is_empty() {
                    out.push(Selected { spans });
                }
            }
        }
        Stage::ScalarFilter { op, l, r } => {
            for set in sets {
                let (l, r) = (eval_scalar(ctx, t, l, &set), eval_scalar(ctx, t, r, &set));
                if compare(op, &l, &r, None) {
                    out.push(set);
                }
            }
        }
        Stage::Group(e) => {
            for set in &sets {
                let mut index: HashMap<String, usize> = HashMap::new();
                for &span in &set.spans {
                    if ctx.done() {
                        return Vec::new();
                    }
                    let k = Scope::bound(t, span).eval(e).key();
                    let i = *index.entry(k).or_insert_with(|| {
                        out.push(Selected::default());
                        out.len() - 1
                    });
                    out[i].spans.push(span);
                }
            }
        }
        Stage::Select => return sets,
        Stage::Coalesce => {
            let all = sets.into_iter().map(|set| set.spans).collect();
            return vec![Selected { spans: union(all) }];
        }
    }
    out
}

/// Go converts a float outside int64 to the smallest int64 on amd64.
fn go_int64(f: f64) -> i64 {
    if f.is_nan() || f >= 9_223_372_036_854_775_808.0 || f < -9_223_372_036_854_775_808.0 {
        return i64::MIN;
    }
    f as i64
}

fn typed_number(k: Kind, f: f64) -> Value {
    if k == Kind::Duration {
        return Value::duration(go_int64(f));
    }
    Value::float(f)
}

fn eval_scalar(ctx: &Ctx, t: &Trace, e: &Expr, set: &Selected) -> Value {
    match e {
        Expr::Aggregate { func, e } => {
            if func == "count" {
                return Value::int(set.spans.len() as i64);
            }
            let Some(e) = e else {
                return Value::default();
            };
            let mut result = Value::default();
            let (mut sum, mut mean) = (0f64, 0f64);
            let mut integer_sum = 0i128;
            let mut n = 0i64;
            for &span in &set.spans {
                if ctx.done() {
                    return Value::default();
                }
                let v = Scope::bound(t, span).eval(e);
                if !v.numeric() {
                    continue;
                }
                n += 1;
                match func.as_str() {
                    "min" => {
                        if result.is_nil() || compare("<", &v, &result, None) {
                            result = v;
                        }
                    }
                    "max" => {
                        if result.is_nil() || compare(">", &v, &result, None) {
                            result = v;
                        }
                    }
                    _ => {
                        if func == "avg" {
                            mean = update_mean(mean, v.as_float(), n);
                        } else {
                            sum += v.as_float();
                        }
                        if result.is_nil() {
                            result.k = v.k;
                        } else if result.k != v.k {
                            result.k = Kind::Float;
                        }
                        if func == "sum" && result.k != Kind::Float {
                            integer_sum += v.i as i128;
                        }
                    }
                }
            }
            if n == 0 {
                return Value::default();
            }
            match func.as_str() {
                "sum" if result.k == Kind::Float => Value::float(sum),
                // Check only the final total so cancellation is order independent.
                "sum" => i64::try_from(integer_sum)
                    .map(|i| Value::of(result.k, i))
                    .unwrap_or_default(),
                "avg" => typed_number(result.k, mean),
                _ => result,
            }
        }
        Expr::Static(v) => v.clone(),
        Expr::Unary { e, .. } => arithmetic("*", &eval_scalar(ctx, t, e, set), &Value::int(-1)),
        Expr::Binary(e) => arithmetic(
            &e.op,
            &eval_scalar(ctx, t, &e.l, set),
            &eval_scalar(ctx, t, &e.r, set),
        ),
        Expr::Attr(_) => Value::default(),
    }
}

/// Evaluates a spanset expression on the spans of one input spanset.
fn eval_spanset(ctx: &Ctx, t: &Trace, e: &Spanset, set: &Selected) -> Vec<Bound> {
    match e {
        Spanset::Filter(f) => {
            let mut out = Vec::new();
            for &span in &set.spans {
                if ctx.done() {
                    return Vec::new();
                }
                // Each operand owns its bindings until a relation decides which
                // matches survive.
                let mut bound = span;
                if f.matches(ctx, t, &mut bound) {
                    out.push(bound);
                }
            }
            out
        }
        Spanset::Pipeline(p) => union(
            p.eval(ctx, t, vec![set.clone()])
                .into_iter()
                .map(|result| result.spans)
                .collect(),
        ),
        Spanset::Op { op, l, r } => {
            let l = eval_spanset(ctx, t, l, set);
            let r = eval_spanset(ctx, t, r, set);
            match op.as_str() {
                "&&" if l.is_empty() || r.is_empty() => Vec::new(),
                "&&" | "||" => union(vec![l, r]),
                _ => structural(ctx, t, op, l, r),
            }
        }
    }
}

/// Merges span lists of one trace, in the trace's order, without repeats.
pub(super) fn union(mut lists: Vec<Vec<Bound>>) -> Vec<Bound> {
    if lists.len() == 1 {
        return lists.remove(0);
    }
    let mut index: HashMap<usize, usize> = HashMap::new();
    let mut out: Vec<Bound> = Vec::new();
    for s in lists.into_iter().flatten() {
        match index.get(&s.span) {
            None => {
                index.insert(s.span, out.len());
                out.push(s);
            }
            // A span retained on both sides may bind a different scope on each
            // side. Keep the first retained match for each scope.
            Some(&i) => {
                out[i].event = out[i].event.or(s.event);
                out[i].link = out[i].link.or(s.link);
            }
        }
    }
    out.sort_by_key(|s| s.span);
    out
}

/// Relates the spans of l and r through the trace's tree. It returns the spans
/// of r that stand in the relation to a span of l, those that do not for the
/// negated operators, and the spans of both sides that take part in it for the
/// & operators.
fn structural(ctx: &Ctx, t: &Trace, op: &str, l: Vec<Bound>, r: Vec<Bound>) -> Vec<Bound> {
    let (negate, both) = (op.starts_with('!'), op.starts_with('&'));
    if r.is_empty() || (l.is_empty() && !negate) {
        return Vec::new();
    }
    let base = relation_base(op);
    let matched = related_spans(ctx, t, base, &l, &r, negate);
    if !both || matched.is_empty() {
        return matched;
    }
    // The other endpoints are exactly the matches of the reverse relation.
    let others = related_spans(ctx, t, reverse_relation(base), &matched, &l, false);
    union(vec![matched, others])
}

fn related_spans(
    ctx: &Ctx,
    t: &Trace,
    base: &str,
    l: &[Bound],
    r: &[Bound],
    negate: bool,
) -> Vec<Bound> {
    let mut in_l = vec![false; t.spans.len()];
    for s in l {
        in_l[s.span] = true;
    }
    let parent = |s: usize| t.spans[s].parent;
    let mut related: Box<dyn FnMut(usize) -> bool + '_> = match base {
        ">" => Box::new(|s| parent(s).is_some_and(|p| in_l[p])),
        ">>" => {
            // Memoize the path in both directions of the descendant operator. A
            // chain of n spans must not visit every ancestor separately for each
            // span.
            let mut memo: Vec<Option<bool>> = vec![None; t.spans.len()];
            let mut path = Vec::new();
            let in_l = &in_l;
            Box::new(move |s| {
                path.clear();
                let mut found = false;
                let mut p = parent(s);
                while let Some(i) = p {
                    if ctx.done() {
                        return false;
                    }
                    if in_l[i] {
                        found = true;
                        break;
                    }
                    if let Some(known) = memo[i] {
                        found = known;
                        break;
                    }
                    path.push(i);
                    p = parent(i);
                }
                for &i in &path {
                    memo[i] = Some(found);
                }
                found
            })
        }
        "<" => {
            let mut parents = vec![false; t.spans.len()];
            for p in l.iter().filter_map(|c| parent(c.span)) {
                parents[p] = true;
            }
            Box::new(move |s| parents[s])
        }
        "<<" => {
            let mut ancestors = vec![false; t.spans.len()];
            let mut canceled = false;
            'targets: for s in l {
                let mut p = parent(s.span);
                while let Some(i) = p
                    && !ancestors[i]
                {
                    if ctx.done() {
                        canceled = true;
                        break 'targets;
                    }
                    ancestors[i] = true;
                    p = parent(i);
                }
            }
            Box::new(move |s| !canceled && ancestors[s])
        }
        "~" => {
            let mut siblings: HashMap<&str, i64> = HashMap::new();
            for c in l {
                let id = t.spans[c.span].parent_id.as_str();
                if !id.is_empty() {
                    *siblings.entry(id).or_default() += 1;
                }
            }
            let in_l = &in_l;
            Box::new(move |s| {
                let id = t.spans[s].parent_id.as_str();
                let mut n = siblings.get(id).copied().unwrap_or(0);
                if in_l[s] {
                    n -= 1;
                }
                !id.is_empty() && n > 0
            })
        }
        _ => return Vec::new(),
    };
    let mut matched = Vec::new();
    for s in r {
        if ctx.done() {
            return Vec::new();
        }
        if related(s.span) != negate {
            matched.push(*s);
        }
    }
    matched
}
