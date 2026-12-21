use super::*;
use prost::Message;

pub(super) const MISSING_ROOT_SERVICE: &str = "<root span not yet received>";
pub(super) const DEBUG_IDS_ATTRIBUTE: &str = "traceway.debug_ids";

/// A stored span with what a query reads of its trace. The OTLP span is the
/// payload ingest stored; `id` and `parent_id` are Traceway's own.
#[derive(Clone, Debug, Default)]
pub struct Span {
    pub resource: Vec<KeyValue>,
    pub scope: Option<InstrumentationScope>,
    pub s: pb::Span,
    pub id: String,
    pub parent_id: String,
    /// The position of the parent in the trace.
    pub(super) parent: Option<usize>,
    pub(super) children: i64,
    /// The nested set model: a depth-first walk numbers each span on the way in
    /// (left) and on the way out (right).
    pub(super) left: i64,
    pub(super) right: i64,
}

impl Span {
    pub fn start(&self) -> u64 {
        self.s.start_time_unix_nano
    }

    pub fn duration(&self) -> i64 {
        otel_duration(self.s.start_time_unix_nano, self.s.end_time_unix_nano)
    }

    pub fn service_name(&self) -> String {
        match self.resource_attribute("service.name") {
            Some(v) if v.k == Kind::String => v.s,
            _ => String::new(),
        }
    }

    /// Ingest takes the first string service.name for the indexed service column.
    pub(super) fn resource_attribute(&self, key: &str) -> Option<Value> {
        if key != "service.name" {
            return find_attribute(&self.resource, key);
        }
        self.resource.iter().find_map(|kv| {
            (kv.key == key)
                .then(|| string_value(kv))
                .flatten()
                .map(Value::string)
        })
    }

    pub(super) fn in_scope(&self, filters: &HashMap<String, String>) -> bool {
        filters.iter().all(|(name, want)| {
            let (name, scopes): (&str, &[&[KeyValue]]) = if name == "server_name" {
                ("service.name", &[&self.resource])
            } else {
                (name.as_str(), &[&self.resource, &self.s.attributes])
            };
            let mut found = false;
            for kv in scopes.iter().flat_map(|scope| scope.iter()) {
                if kv.key != name {
                    continue;
                }
                if string_value(kv) != Some(want.as_str()) {
                    return false;
                }
                found = true;
            }
            found
        })
    }
}

fn string_value(kv: &KeyValue) -> Option<&str> {
    match kv.value.as_ref()?.value.as_ref()? {
        Field::StringValue(s) => Some(s),
        _ => None,
    }
}

pub(super) fn otel_duration(start: u64, end: u64) -> i64 {
    if end <= start {
        return 0;
    }
    (end - start).min(i64::MAX as u64) as i64
}

/// The spans of one trace in start order: a span's position is its order.
#[derive(Clone, Debug, Default)]
pub struct Trace {
    pub id: String,
    pub spans: Vec<Span>,
    pub root: Option<usize>,
    pub start: u64,
    pub end: u64,
}

impl Trace {
    pub fn root_name(&self) -> String {
        self.root
            .map(|i| self.spans[i].s.name.clone())
            .unwrap_or_default()
    }

    pub fn root_service(&self) -> String {
        match self.root {
            Some(i) => self.spans[i].service_name(),
            None => MISSING_ROOT_SERVICE.into(),
        }
    }

    pub fn duration(&self) -> i64 {
        otel_duration(self.start, self.end)
    }
}

/// A stored span as the span table returns it.
#[derive(Clone, Debug, Default)]
pub struct SpanRow {
    pub trace_id: String,
    pub span_id: String,
    pub parent_span_id: String,
    pub duration: i64,
    pub version: Vec<u8>,
    pub payload: Vec<u8>,
}

fn decode_span(row: &SpanRow) -> Result<Span, Error> {
    let internal = |reason: &str| Error {
        kind: ErrorType::Internal,
        message: format!("span {} of trace {}: {reason}", row.span_id, row.trace_id),
    };
    let mut rs = pb::ResourceSpans::decode(row.payload.as_slice())
        .map_err(|_| internal("proto: cannot parse invalid wire-format data"))?;
    if rs.scope_spans.len() != 1 || rs.scope_spans[0].spans.len() != 1 {
        return Err(internal("the stored payload does not hold one span"));
    }
    let mut scope = rs.scope_spans.remove(0);
    Ok(Span {
        resource: rs.resource.map(|r| r.attributes).unwrap_or_default(),
        scope: scope.scope,
        s: scope.spans.remove(0),
        id: row.span_id.clone(),
        parent_id: row.parent_span_id.clone(),
        ..Span::default()
    })
}

/// Collects the rows of one trace, keeping one row per span id.
#[derive(Default)]
pub struct TraceBuilder {
    pub id: String,
    rows: HashMap<String, SpanRow>,
    pub bytes: i64,
}

fn prefer_row(a: &SpanRow, b: &SpanRow) -> bool {
    if a.duration != b.duration {
        return a.duration > b.duration;
    }
    a.version > b.version
}

impl TraceBuilder {
    pub fn new(id: impl Into<String>) -> TraceBuilder {
        TraceBuilder {
            id: id.into(),
            ..TraceBuilder::default()
        }
    }

    pub fn len(&self) -> usize {
        self.rows.len()
    }

    pub fn add(&mut self, row: SpanRow) {
        if let Some(current) = self.rows.get(&row.span_id) {
            if !prefer_row(&row, current) {
                return;
            }
            self.bytes -= current.payload.len() as i64;
        }
        self.bytes += row.payload.len() as i64;
        self.rows.insert(row.span_id.clone(), row);
    }

    pub fn build(self, ctx: &Ctx, filters: &HashMap<String, String>) -> Result<Trace, Error> {
        let mut t = Trace {
            id: self.id,
            ..Trace::default()
        };
        for row in self.rows.values() {
            ctx.check()?;
            let s = decode_span(row)?;
            if s.in_scope(filters) {
                t.spans.push(s);
            }
        }
        t.spans
            .sort_by(|a, b| a.start().cmp(&b.start()).then_with(|| a.id.cmp(&b.id)));
        let mut by_id = HashMap::with_capacity(t.spans.len());
        for (i, s) in t.spans.iter().enumerate() {
            by_id.insert(s.id.clone(), i);
            if i == 0 || s.start() < t.start {
                t.start = s.start();
            }
            t.end = t.end.max(s.s.end_time_unix_nano);
        }
        for i in 0..t.spans.len() {
            if t.spans[i].parent_id.is_empty() {
                t.root.get_or_insert(i);
                continue;
            }
            if let Some(&parent) = by_id.get(&t.spans[i].parent_id)
                && parent != i
            {
                t.spans[i].parent = Some(parent);
                t.spans[parent].children += 1;
            }
        }
        // A malformed trace may link spans in a ring: cut it where the walk
        // meets its own path, so every later walk up the tree ends.
        let mut state = vec![0u8; t.spans.len()];
        let mut path = Vec::new();
        for s in 0..t.spans.len() {
            path.clear();
            let mut p = Some(s);
            while let Some(i) = p
                && state[i] == 0
            {
                state[i] = 1;
                path.push(i);
                if let Some(parent) = t.spans[i].parent
                    && state[parent] == 1
                {
                    t.spans[parent].children -= 1;
                    t.spans[i].parent = None;
                }
                p = t.spans[i].parent;
            }
            for &i in &path {
                state[i] = 2;
            }
        }
        number_nested_set(&mut t);
        Ok(t)
    }
}

fn number_nested_set(t: &mut Trace) {
    let mut children: Vec<Vec<usize>> = vec![Vec::new(); t.spans.len()];
    let mut roots = Vec::new();
    for (i, s) in t.spans.iter().enumerate() {
        match s.parent {
            Some(parent) => children[parent].push(i),
            None => roots.push(i),
        }
    }
    let mut n = 0;
    let mut stack: Vec<(usize, usize)> = Vec::new();
    for root in roots {
        n += 1;
        t.spans[root].left = n;
        stack.push((root, 0));
        while let Some(top) = stack.last_mut() {
            let kids = &children[top.0];
            if top.1 < kids.len() {
                let child = kids[top.1];
                top.1 += 1;
                n += 1;
                t.spans[child].left = n;
                stack.push((child, 0));
                continue;
            }
            n += 1;
            t.spans[top.0].right = n;
            stack.pop();
        }
    }
}
