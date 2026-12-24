mod actions;
mod api;
mod parse;
mod plan;
mod stages;
mod syntax;
mod template;
mod windows;
use super::*;
pub use api::api;
pub(super) use api::go_duration;
use plan::{Field, Kind, LEVELS, UNKNOWN_SERVICE};
use regex::Regex;
use std::time::Instant;

type Apply = Box<dyn FnMut(&mut Vec<Line>) -> Result<()>>;
type Test = Box<dyn Fn(&str) -> bool>;

const MS: i64 = 1_000_000;
/// Loki's default max_query_length, in nanoseconds.
pub(super) const MAX_RANGE: i64 = 721 * 3_600_000_000_000;
const MAX_LINES: usize = 5_000_000;
const MAX_SERIES: usize = 50_000;
const MAX_CELLS: usize = 100_000;
const MAX_POINTS: usize = 10_000_000;
const MAX_BYTES: i64 = 32 << 20;
const UNSCOPED_SEARCH: i64 = (24 * 3600 + 300) * 1_000_000_000;
const TIMEOUT: Duration = Duration::from_secs(30);
pub(super) const TIMED_OUT: &str =
    "the query timed out after 30s; shorten the range or narrow the stream selector";
const BATCH: usize = 1024;

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum Cat {
    Stream,
    Meta,
    Parsed,
}

/// One log line while its pipeline runs: its text and its labels, each of a
/// Loki kind (a missing kind is a parsed label).
pub(super) struct Line {
    pub labels: Labels,
    kinds: BTreeMap<String, Cat>,
    at: i64,
    body: String,
    value: f64,
}

fn reserved(name: &str) -> bool {
    matches!(name, "__error__" | "__error_details__" | "__name__")
}

/// Turns an attribute name into a label name, one underscore per byte a label
/// cannot hold, as Loki does on OTLP ingest.
fn escape_label(name: &str) -> String {
    if name.is_empty() {
        return "_".into();
    }
    name.bytes()
        .enumerate()
        .map(|(i, c)| {
            if c == b'_' || c.is_ascii_alphabetic() || i > 0 && c.is_ascii_digit() {
                c as char
            } else {
                '_'
            }
        })
        .collect()
}

impl Line {
    fn cat(&self, name: &str) -> Cat {
        self.kinds.get(name).copied().unwrap_or(Cat::Parsed)
    }
    /// Adds a label unless one of that name came first or the value is empty.
    fn add(&mut self, name: String, value: &str, cat: Cat) {
        if value.is_empty() || self.labels.contains_key(&name) {
            return;
        }
        if cat != Cat::Parsed {
            self.kinds.insert(name.clone(), cat);
        }
        self.labels.insert(name, value.into());
    }
    fn add_attributes(&mut self, attrs: &Labels, cat: Cat) {
        for (k, v) in attrs {
            let mut name = escape_label(k);
            if reserved(&name) {
                name.push_str("_extracted")
            }
            self.add(name, v, cat)
        }
    }
    /// Sets a label, keeping the kind of one it replaces. An empty value removes it.
    pub fn set(&mut self, name: &str, value: String) {
        if value.is_empty() {
            self.remove(name);
            return;
        }
        if !self.labels.contains_key(name) {
            self.kinds.remove(name);
        }
        self.labels.insert(name.into(), value);
    }
    pub fn rename(&mut self, name: &str, value: String) {
        self.kinds.remove(name);
        self.labels.insert(name.into(), value);
    }
    /// Sets a label a parser extracted. One that would overwrite a stream label
    /// or structured metadata is named with _extracted instead, as in Loki.
    pub fn set_parsed(&mut self, name: &str, value: String) {
        let mut name = name.to_string();
        if reserved(&name) {
            name.push_str("_extracted")
        }
        while self.labels.contains_key(&name) && self.cat(&name) != Cat::Parsed {
            name.push_str("_extracted")
        }
        self.set(&name, value)
    }
    pub fn remove(&mut self, name: &str) {
        self.labels.remove(name);
        self.kinds.remove(name);
    }
    pub fn tidy(&mut self) {
        let labels = &self.labels;
        self.kinds.retain(|k, _| labels.contains_key(k));
    }
    /// Records the first error of a line, as Loki keeps it.
    pub fn set_err(&mut self, kind: &str, details: &str) {
        if self.labels.contains_key("__error__") {
            return;
        }
        self.rename("__error__", kind.into());
        if !details.is_empty() {
            self.rename("__error_details__", details.into());
        }
    }
    fn of(&self, cat: Cat) -> Labels {
        self.labels
            .iter()
            .filter(|(k, _)| self.cat(k) == cat)
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect()
    }
}

struct Record {
    at: i64,
    service: String,
    body: String,
    trace_id: String,
    span_id: String,
    scope_name: String,
    severity_text: String,
    severity_number: u8,
    resource: Labels,
    log: Labels,
    scope: Labels,
}

impl Record {
    /// The record's own fields come before any attribute, so an attribute named
    /// detected.level cannot replace the level SQL filters on.
    fn line(self) -> Line {
        let mut l = Line {
            labels: Labels::new(),
            kinds: BTreeMap::new(),
            at: self.at,
            body: self.body,
            value: 1.,
        };
        let service = if self.service.is_empty() {
            UNKNOWN_SERVICE
        } else {
            &self.service
        };
        l.add("service_name".into(), service, Cat::Stream);
        let level = LEVELS[plan::level_of(&self.severity_text, self.severity_number)];
        l.add("detected_level".into(), level, Cat::Meta);
        l.add("severity_text".into(), &self.severity_text, Cat::Meta);
        if self.severity_number > 0 {
            l.add(
                "severity_number".into(),
                &self.severity_number.to_string(),
                Cat::Meta,
            );
        }
        l.add("trace_id".into(), &self.trace_id, Cat::Meta);
        l.add("span_id".into(), &self.span_id, Cat::Meta);
        l.add("scope_name".into(), &self.scope_name, Cat::Meta);
        l.add_attributes(&self.resource, Cat::Stream);
        l.add_attributes(&self.log, Cat::Meta);
        l.add_attributes(&self.scope, Cat::Meta);
        l
    }

    /// Signed filters name original attributes. Escaping a key or choosing one
    /// scope when two disagree could admit another account's records.
    fn matches_tags(&self, filters: &Query) -> bool {
        filters.iter().all(|(key, want)| {
            if key == "server_name" {
                return self.service == *want;
            }
            let mut found = false;
            for attrs in [&self.resource, &self.log, &self.scope] {
                if let Some(value) = attrs.get(key) {
                    if value != want {
                        return false;
                    }
                    found = true;
                }
            }
            found
        })
    }
}

#[derive(Default)]
pub(super) struct Stats {
    lines: usize,
    bytes: usize,
}
impl Stats {
    fn add(&mut self, lines: usize, bytes: usize) -> Result<()> {
        self.lines += lines;
        self.bytes += bytes;
        if self.lines > MAX_LINES {
            return Err(err(
                400,
                &format!(
                    "the query would read more than {MAX_LINES} log lines; shorten the range or narrow the stream selector"
                ),
            ));
        }
        Ok(())
    }
    fn summary(&self, started: Instant, returned: usize) -> Value {
        let secs = started.elapsed().as_secs_f64();
        let per = |n: usize| {
            if secs > 0. {
                (n as f64 / secs) as i64
            } else {
                0
            }
        };
        json!({"summary":{"bytesProcessedPerSecond":per(self.bytes),"linesProcessedPerSecond":per(self.lines),
            "totalBytesProcessed":self.bytes,"totalLinesProcessed":self.lines,"execTime":secs,"totalEntriesReturned":returned}})
    }
}

#[derive(Clone, Copy, PartialEq)]
enum Order {
    Unordered,
    Ascending,
    Descending,
}

struct Scan<'a> {
    filter: &'a plan::Filter,
    after: i64,
    until: i64,
    order: Order,
    limit: usize,
}

fn attributes(raw: String) -> Result<Labels> {
    if raw.is_empty() {
        return Ok(Labels::new());
    }
    serde_json::from_str(&raw).map_err(internal)
}

/// Hands the records a query reads to `each` one at a time, until it answers false.
fn scan(
    db: &telemetry::Connection,
    id: &str,
    s: &Scan,
    deadline: Instant,
    mut each: impl FnMut(Record) -> Result<bool>,
) -> Result<()> {
    let mut args = vec![];
    let condition = s.filter.sql(id, s.after, s.until, &mut args)?;
    let mut sql = format!(
        "SELECT timestamp,service_name,body,trace_id,span_id,scope_name,severity_text,severity_number,resource_attributes,log_attributes,scope_attributes FROM log_records WHERE {condition}"
    );
    match s.order {
        Order::Ascending => sql.push_str(" ORDER BY timestamp,id"),
        Order::Descending => sql.push_str(" ORDER BY timestamp DESC,id DESC"),
        Order::Unordered => {}
    }
    if s.limit > 0 {
        sql.push_str(&format!(" LIMIT {}", s.limit));
    }
    let mut statement = db.prepare(&sql)?;
    let mut rows = statement.query(telemetry::params_from_iter(args))?;
    let mut n = 0usize;
    while let Some(row) = rows.next()? {
        n += 1;
        if n.is_multiple_of(BATCH) && Instant::now() > deadline {
            return Err(err(504, TIMED_OUT));
        }
        let record = Record {
            at: date(&display_date(row.get(0)?))?
                .timestamp_nanos_opt()
                .ok_or_else(invalid)?,
            service: row.get(1)?,
            body: row.get(2)?,
            trace_id: row.get(3)?,
            span_id: row.get(4)?,
            scope_name: row.get(5)?,
            severity_text: row.get(6)?,
            severity_number: row.get(7)?,
            resource: attributes(row.get(8)?)?,
            log: attributes(row.get(9)?)?,
            scope: attributes(row.get(10)?)?,
        };
        if !each(record)? {
            break;
        }
    }
    if Instant::now() > deadline {
        return Err(err(504, TIMED_OUT));
    }
    Ok(())
}

fn split_selector(s: &str) -> Result<(&str, &str)> {
    let mut quoted = false;
    let mut escape = false;
    for (i, c) in s.char_indices() {
        if escape {
            escape = false;
            continue;
        }
        match c {
            '\\' if quoted => escape = true,
            '"' => quoted = !quoted,
            '}' if !quoted => return Ok(s.split_at(i + 1)),
            _ => {}
        }
    }
    Err(err(400, "expected closing brace"))
}

/// A stream selector and its compiled pipeline.
struct Pipeline {
    stages: Vec<Apply>,
    kinds: Vec<Kind>,
    unwrap: Option<String>,
}
impl Pipeline {
    fn run(&mut self, rows: &mut Vec<Line>) -> Result<()> {
        for stage in &mut self.stages {
            if rows.is_empty() {
                break;
            }
            stage(rows)?;
        }
        Ok(())
    }
}

fn compile_stage(s: &str, metric: bool) -> Result<(Apply, Kind)> {
    if s == "unpack" || s == "json" || s.starts_with("json ") {
        let unpack = s == "unpack";
        let raw = s.strip_prefix("json").unwrap_or_default().trim();
        return Ok((parse::json(raw, unpack)?, Kind::Parser { unpack }));
    }
    if s == "logfmt" || s.starts_with("logfmt ") {
        return Ok((
            parse::logfmt(s[6..].trim())?,
            Kind::Parser { unpack: false },
        ));
    }
    if s == "decolorize" {
        let re = Regex::new(r"\x1b\[[0-9;?]*[ -/]*[@-~]").unwrap();
        let apply: Apply = Box::new(move |rows: &mut Vec<Line>| {
            for l in rows {
                if l.body.contains('\x1b') {
                    l.body = re.replace_all(&l.body, "").into_owned()
                }
            }
            Ok(())
        });
        return Ok((apply, Kind::Decolorize));
    }
    if let Some(raw) = s.strip_prefix("pattern ") {
        let pattern = stages::Pattern::new(&stages::literal(raw.trim())?)?;
        let apply: Apply = Box::new(move |rows: &mut Vec<Line>| {
            for line in rows {
                let body = line.body.clone();
                for (name, value) in pattern.capture(&body) {
                    line.set_parsed(name, value.into())
                }
            }
            Ok(())
        });
        return Ok((apply, Kind::Parser { unpack: false }));
    }
    if let Some(raw) = s.strip_prefix("regexp ") {
        let expr = stages::literal(raw.trim())?;
        let re = go_regex::compile(&expr).map_err(|e| err(400, &e))?;
        let names: Vec<String> = re.capture_names().flatten().map(String::from).collect();
        if names.is_empty() {
            return Err(err(400, "regexp requires a named capture"));
        }
        let apply: Apply = Box::new(move |rows: &mut Vec<Line>| {
            for line in rows {
                let Some(captures) = re.captures(&line.body) else {
                    continue;
                };
                let values: Vec<_> = names
                    .iter()
                    .map(|n| captures.name(n).map_or("", |m| m.as_str()).to_string())
                    .collect();
                for (name, value) in names.iter().zip(values) {
                    line.set_parsed(name, value)
                }
            }
            Ok(())
        });
        return Ok((apply, Kind::Parser { unpack: false }));
    }
    if let Some(t) = s.strip_prefix("line_format ") {
        let (apply, mut sources) = stages::render(t.trim(), false)?;
        return Ok((apply, Kind::LineFormat(sources.pop().unwrap_or_default())));
    }
    if let Some(t) = s.strip_prefix("label_format ") {
        let (apply, sources) = stages::render(t.trim(), true)?;
        return Ok((apply, Kind::LabelFormat(sources)));
    }
    if let Some(t) = s.strip_prefix("keep ").or_else(|| s.strip_prefix("drop ")) {
        let keep = s.starts_with("keep ");
        let (apply, names) = stages::retain(t, keep)?;
        return Ok((apply, if keep { Kind::Keep } else { Kind::Drop(names) }));
    }
    if let Some(label) = s.strip_prefix("unwrap ") {
        if !metric {
            return Err(err(
                400,
                "unwrap can only be used inside a range aggregation such as sum_over_time",
            ));
        }
        return Ok((parse::unwrap(label.trim())?, Kind::Unwrap));
    }
    let condition = parse::Condition::parse(s)?;
    let kind = Kind::LabelFilter(
        condition
            .conjunction()
            .map(|m| m.into_iter().cloned().collect()),
        condition.compares_numbers(),
    );
    Ok((parse::filter(condition), kind))
}

fn compile(s: &str, metric: bool) -> Result<Pipeline> {
    let re = Regex::new(r#"^(\|=|!=|\|~|!~|\|>|!>)\s*("(?:\\.|[^"\\])*"|`[^`]*`)"#).unwrap();
    let alternatives = Regex::new(r#"^(?:"(?:\\.|[^"\\])*"|`[^`]*`)"#).unwrap();
    let mut p = Pipeline {
        stages: vec![],
        kinds: vec![],
        unwrap: None,
    };
    let mut rest = s.trim();
    while !rest.is_empty() {
        let unwrapped = p.unwrap.is_some();
        if let Some(c) = re.captures(rest) {
            if unwrapped {
                return Err(err(400, "only label filters may follow unwrap"));
            }
            let mut tests = vec![stages::literal(&c[2])?];
            let op = c[1].to_string();
            rest = rest[c[0].len()..].trim_start();
            while let Some(more) = rest.strip_prefix("or ") {
                let cap = alternatives
                    .captures(more.trim_start())
                    .ok_or_else(invalid)?;
                tests.push(stages::literal(&cap[0])?);
                rest = more.trim_start()[cap[0].len()..].trim_start()
            }
            let include = op.starts_with('|');
            let found = tests
                .iter()
                .map(|needle| -> Result<Test> {
                    Ok(match op.as_bytes()[1] {
                        b'>' => {
                            let pattern = stages::Pattern::new(needle)?;
                            Box::new(move |s| pattern.matches(s))
                        }
                        b'~' => {
                            let re = go_regex::compile(needle).map_err(|e| err(400, &e))?;
                            Box::new(move |s| re.is_match(s))
                        }
                        _ => {
                            let needle = needle.clone();
                            Box::new(move |s| s.contains(&needle))
                        }
                    })
                })
                .collect::<Result<Vec<_>>>()?;
            p.stages.push(Box::new(move |rows: &mut Vec<Line>| {
                rows.retain(|l| found.iter().any(|f| f(&l.body)) == include);
                Ok(())
            }));
            p.kinds.push(Kind::Line(op, tests));
        } else if let Some(r) = rest.strip_prefix('|') {
            let (command, next) = stages::split(r, '|');
            let (apply, kind) = compile_stage(command.trim(), metric)?;
            if unwrapped && !matches!(kind, Kind::LabelFilter(..)) {
                return Err(err(400, "only label filters may follow unwrap"));
            }
            if matches!(kind, Kind::Unwrap) {
                let label = command.trim().strip_prefix("unwrap").unwrap_or_default();
                p.unwrap = Some(parse::unwrap_label(label.trim())?);
            }
            p.stages.push(apply);
            p.kinds.push(kind);
            rest = next.trim_start();
        } else {
            return Err(err(400, "invalid pipeline"));
        }
    }
    Ok(p)
}

/// Prometheus' text form of a label set, as error messages show it.
fn label_text(labels: &Labels) -> String {
    let items: Vec<_> = labels
        .iter()
        .map(|(k, v)| format!("{k}={}", json!(v)))
        .collect();
    format!("{{{}}}", items.join(", "))
}

fn text_cost(s: &str) -> i64 {
    let mut n = s.len() as i64;
    for c in s.chars() {
        match c {
            '"' | '\\' => n += 1,
            c if c < ' ' || matches!(c, '<' | '>' | '&' | '\u{2028}' | '\u{2029}' | '\u{fffd}') => {
                n += 5
            }
            _ => {}
        }
    }
    n
}

fn charge(budget: &mut i64, line: &str, labels: &Labels) -> Result<()> {
    *budget -= 256 + text_cost(line);
    for (k, v) in labels {
        *budget -= 64 + text_cost(k) + text_cost(v);
    }
    if *budget < 0 {
        return Err(err(
            400,
            &format!(
                "the log result exceeds the {} MiB response budget; reduce the limit, shorten the range or return fewer labels",
                MAX_BYTES >> 20
            ),
        ));
    }
    Ok(())
}

pub(super) struct LogRequest<'a> {
    pub query: &'a str,
    pub start: i64,
    pub end: i64,
    pub limit: usize,
    pub forward: bool,
    pub interval: i64,
}

fn parse_log(query: &str, metric: bool) -> Result<(VectorSelector, Pipeline)> {
    let (select, pipe) = split_selector(query.trim())?;
    Ok((selector(select)?, compile(pipe, metric)?))
}

/// Evaluates a log query: the first lines from the end of the range backwards
/// (or from its start forwards) that pass the pipeline, newest first unless forward.
pub(super) fn run_logs(
    db: &telemetry::Connection,
    id: &str,
    req: &LogRequest,
    stats: &mut Stats,
) -> Result<Vec<Line>> {
    let deadline = Instant::now() + TIMEOUT;
    let (selector, mut pipeline) = parse_log(req.query, false)?;
    let p = plan::plan(&selector.matchers.matchers, &pipeline.kinds);
    p.check_body_search(req.end - req.start)?;
    let mut budget = MAX_BYTES;
    let mut entries: Vec<Line> = vec![];
    let mut window = 300_000_000_000i64;
    let (mut lo, mut hi) = (req.start, req.end);
    let limit = req.limit;
    let mut flush = |batch: &mut Vec<Line>, entries: &mut Vec<Line>| -> Result<bool> {
        pipeline.run(batch)?;
        for line in batch.drain(..) {
            charge(&mut budget, &line.body, &line.labels)?;
            entries.push(line);
            if entries.len() >= limit {
                return Ok(false);
            }
        }
        Ok(true)
    };
    while entries.len() < limit {
        if req.forward {
            if lo >= req.end {
                break;
            }
            hi = req.end.min(lo.saturating_add(window));
        } else {
            if hi <= req.start {
                break;
            }
            lo = req.start.max(hi.saturating_sub(window));
        }
        let s = Scan {
            filter: &p.filter,
            after: lo - 1,
            until: hi - 1,
            order: if req.forward {
                Order::Ascending
            } else {
                Order::Descending
            },
            limit: if p.exact && req.interval == 0 {
                limit - entries.len()
            } else {
                0
            },
        };
        let mut batch = vec![];
        let mut more = true;
        scan(db, id, &s, deadline, |r| {
            stats.add(1, r.body.len())?;
            if req.interval > 0
                && let Some(last) = entries.last()
                && (r.at - last.at).abs() < req.interval
            {
                return Ok(true);
            }
            let line = r.line();
            if !matches(&selector, &line.labels) {
                return Ok(true);
            }
            batch.push(line);
            if req.interval > 0 || batch.len() >= BATCH {
                more = flush(&mut batch, &mut entries)?;
            }
            Ok(more)
        })?;
        if more {
            flush(&mut batch, &mut entries)?;
        }
        if req.forward {
            lo = hi
        } else {
            hi = lo
        }
        window = window.saturating_mul(4);
    }
    entries.truncate(limit);
    Ok(entries)
}

/// Formats log lines as Loki's streams, by stream labels when categorized.
pub(super) fn streams(entries: Vec<Line>, categorize: bool) -> Value {
    let mut streams = indexmap::IndexMap::<Labels, Vec<Value>>::new();
    for line in entries {
        if categorize {
            let (meta, parsed) = (line.of(Cat::Meta), line.of(Cat::Parsed));
            let mut extra = json!({});
            if !meta.is_empty() {
                extra["structuredMetadata"] = json!(meta)
            }
            if !parsed.is_empty() {
                extra["parsed"] = json!(parsed)
            }
            streams
                .entry(line.of(Cat::Stream))
                .or_default()
                .push(json!([line.at.to_string(), line.body, extra]));
        } else {
            streams
                .entry(line.labels)
                .or_default()
                .push(json!([line.at.to_string(), line.body]));
        }
    }
    let result: Vec<_> = streams
        .into_iter()
        .map(|(stream, values)| json!({"stream":stream,"values":values}))
        .collect();
    json!(result)
}

struct Agg {
    func: String,
    param: f64,
    selector: VectorSelector,
    pipeline: Pipeline,
    range: i64,
    offset: i64,
    grouping: Option<(bool, Vec<String>)>,
}

const RANGE_FUNCS: [(&str, Option<bool>); 15] = [
    ("count_over_time", Some(false)),
    ("bytes_over_time", Some(false)),
    ("bytes_rate", Some(false)),
    ("absent_over_time", None),
    ("rate", None),
    ("rate_counter", Some(true)),
    ("sum_over_time", Some(true)),
    ("avg_over_time", Some(true)),
    ("min_over_time", Some(true)),
    ("max_over_time", Some(true)),
    ("stdvar_over_time", Some(true)),
    ("stddev_over_time", Some(true)),
    ("quantile_over_time", Some(true)),
    ("first_over_time", Some(true)),
    ("last_over_time", Some(true)),
];

fn placeholder(i: usize) -> String {
    format!("__logql_{i}__")
}

/// promql-parser's `parse_duration`, which panics on a number of seconds no `Duration` holds, up
/// to the longest duration Go has.
pub(super) fn parse_duration(raw: &str) -> std::result::Result<Duration, String> {
    let invalid = || format!("not a valid duration string: {raw:?}");
    if raw
        .parse::<f64>()
        .is_ok_and(|f| !(0. ..1.8e19).contains(&f))
    {
        return Err(invalid());
    }
    promql_parser::util::parse_duration(raw).and_then(|d| {
        i64::try_from(d.as_nanos())
            .map(|_| d)
            .map_err(|_| invalid())
    })
}

fn signed_duration(s: &str) -> Result<i64> {
    let (negative, raw) = match s.strip_prefix('-') {
        Some(rest) => (true, rest),
        None => (false, s),
    };
    let ms = parse_duration(raw)
        .map_err(|e| err(400, &format!("invalid offset {s}: {e}")))?
        .as_millis() as i64;
    Ok(if negative { -ms } else { ms })
}

static DASHBOARD_VARIABLE: std::sync::LazyLock<Regex> =
    std::sync::LazyLock::new(|| Regex::new(r"\$\{?[A-Za-z_]\w*|\[\[[A-Za-z_]\w*").unwrap());

impl Agg {
    fn validate(&self) -> Result<()> {
        if self.func == "rate_counter" {
            return Err(err(
                400,
                "rate_counter is not supported; use rate or sum_over_time",
            ));
        }
        let needs = RANGE_FUNCS
            .iter()
            .find(|(f, _)| *f == self.func)
            .and_then(|(_, n)| *n);
        let unwrapped = self.pipeline.unwrap.is_some();
        let f = &self.func;
        if needs == Some(true) && !unwrapped {
            return Err(err(
                400,
                &format!("{f} needs an unwrapped value, as in {f}({{...}} | unwrap latency [5m])"),
            ));
        }
        if needs == Some(false) && unwrapped {
            return Err(err(
                400,
                &format!("{f} counts lines and cannot take an unwrapped value"),
            ));
        }
        if f == "quantile_over_time" && !(0. ..=1.).contains(&self.param) {
            return Err(err(400, "the quantile must be between 0 and 1"));
        }
        if (self.range as i128 + self.offset.abs() as i128) * MS as i128 > MAX_RANGE as i128 {
            return Err(err(
                400,
                &format!(
                    "the range and offset of {f} exceed the limit; a query may read at most 721h0m0s"
                ),
            ));
        }
        if self.grouping.is_some() && !unwrapped && f != "absent_over_time" {
            return Err(err(
                400,
                "grouping is only allowed on range aggregations of unwrapped values; group with sum by (...) instead",
            ));
        }
        Ok(())
    }
}

pub(super) struct MetricQuery {
    expr: Expr,
    aggs: Vec<Agg>,
}

impl MetricQuery {
    /// The PromQL the range aggregations were cut out of, as the engine evaluates it.
    pub(super) fn promql(&self) -> String {
        self.expr.to_string()
    }
    pub(super) fn looks_ahead(&self) -> bool {
        self.aggs.iter().any(|a| a.offset < 0)
    }
}

/// The query with each `#` comment blanked out, byte for byte, so positions stay where they were.
fn blank_comments(q: &str) -> std::borrow::Cow<'_, str> {
    if !q.contains('#') {
        return q.into();
    }
    let (mut out, mut quote, mut escape, mut comment) =
        (String::with_capacity(q.len()), None, false, false);
    for c in q.chars() {
        if comment {
            comment = c != '\n';
            if comment {
                out.extend(std::iter::repeat_n(' ', c.len_utf8()));
                continue;
            }
        } else if let Some(open) = quote {
            if escape {
                escape = false
            } else if c == '\\' && open == '"' {
                escape = true
            } else if c == open {
                quote = None
            }
        } else if c == '"' || c == '`' {
            quote = Some(c)
        } else if c == '#' {
            comment = true;
            out.push(' ');
            continue;
        }
        out.push(c);
    }
    out.into()
}

pub(super) fn parse_metric(q: &str, dashboard: bool) -> Result<MetricQuery> {
    let blanked = blank_comments(q);
    let q = blanked.as_ref();
    if q.len() > 16384 {
        return Err(err(
            400,
            &format!(
                "the query is {} bytes long; a query may be at most 16384",
                q.len()
            ),
        ));
    }
    let first = q
        .trim_start()
        .trim_start_matches(['(', ' ', '\t', '\n', '\r']);
    if dashboard && first.starts_with('{') {
        return Err(err(
            400,
            "a widget charts numbers, so its query must be a metric query, such as sum(count_over_time({service_name=\"api\"}[$__auto]))",
        ));
    }
    if dashboard && !q.contains('$') {
        syntax::check(q)?;
    }
    if let Some(m) = Regex::new(r"__logql_\d+__").unwrap().find(q) {
        return Err(err(
            400,
            &format!(
                "parse error at position {}: reserved selector name",
                m.start() + 1
            ),
        ));
    }
    let mut aggs = vec![];
    let mut query = String::new();
    let mut rest = q;
    let head = Regex::new(r"(?s)([a-z_]+)\s*\(\s*((?:-?[0-9.]+\s*,\s*)?)$").unwrap();
    let tail = Regex::new(
        r"(?s)^\[([^\]]+)\]\s*(?:offset\s+(-?[0-9a-z.]+)\s*)?\)\s*(?:(by|without)\s*\(([^)]*)\))?",
    )
    .unwrap();
    loop {
        let (prefix, after) = stages::split(rest, '{');
        if after.is_empty() {
            query.push_str(rest);
            break;
        }
        if aggs.len() >= 100 {
            return Err(err(400, "too many log selectors"));
        }
        let function = head.captures(prefix).ok_or_else(|| {
            err(
                400,
                "a stream selector can only appear in a log query or inside a range aggregation such as count_over_time({...}[5m])",
            )
        })?;
        let func = function[1].to_string();
        let position = q.len() - rest.len() + function.get(1).unwrap().start();
        if !RANGE_FUNCS.iter().any(|(f, _)| *f == func) {
            return Err(err(
                400,
                "a stream selector can only appear in a log query or inside a range aggregation such as count_over_time({...}[5m])",
            ));
        }
        let param = function[2].trim().trim_end_matches(',').trim();
        if func == "quantile_over_time" && param.is_empty() {
            return Err(err(400, "quantile_over_time takes the quantile first"));
        }
        if func != "quantile_over_time" && !param.is_empty() {
            return Err(invalid());
        }
        query.push_str(&prefix[..function.get(0).unwrap().start()]);
        let (select, pipe) = split_selector(after)?;
        let (pipe, suffix) = stages::split(pipe, '[');
        if dashboard
            && (DASHBOARD_VARIABLE.is_match(select)
                || DASHBOARD_VARIABLE.is_match(suffix.split(')').next().unwrap_or(""))
                || compile(pipe, true)?.kinds.iter().any(|k| {
                    matches!(k, Kind::Line(_, values) if values.iter().any(|v| DASHBOARD_VARIABLE.is_match(v)))
                }))
        {
            return Err(err(
                400,
                "a dashboard query can use $__interval, $__auto, $__rate_interval and $__range, and no other variable",
            ));
        }
        let args = tail.captures(suffix).ok_or_else(invalid)?;
        rest = &suffix[args[0].len()..];
        let range = parse_duration(&args[1])
            .map_err(|_| err(400, &format!("invalid range {:?}", &args[1])))?
            .as_millis() as i64;
        if range <= 0 {
            return Err(err(400, &format!("invalid range {:?}", &args[1])));
        }
        let grouping = match (args.get(3), args.get(4)) {
            (Some(kind), Some(list)) => {
                let mut labels: Vec<String> = vec![];
                for name in list.as_str().split(',').map(str::trim) {
                    if name.is_empty() {
                        continue;
                    }
                    if labels.iter().any(|l| l == name) {
                        return Err(err(400, &format!("duplicate grouping label {name:?}")));
                    }
                    labels.push(name.into());
                }
                Some((kind.as_str() == "by", labels))
            }
            _ => None,
        };
        let agg = Agg {
            param: if param.is_empty() {
                0.
            } else {
                param.parse().map_err(|_| err(400, "invalid quantile"))?
            },
            func,
            selector: selector(select)?,
            pipeline: compile(pipe, true)?,
            range,
            offset: args
                .get(2)
                .map(|s| signed_duration(s.as_str()))
                .transpose()?
                .unwrap_or(0),
            grouping,
        };
        agg.validate().map_err(|e| {
            err(
                400,
                &format!("parse error at position {}: {}", position + 1, e.message()),
            )
        })?;
        query.push_str(&placeholder(aggs.len()));
        aggs.push(agg);
    }
    if dashboard && DASHBOARD_VARIABLE.is_match(&query) {
        return Err(err(
            400,
            "a dashboard query can use $__interval, $__auto, $__rate_interval and $__range, and no other variable",
        ));
    }
    super::promql::expression(&query).map_err(|e| match aggs.is_empty() {
        true => err(400, &e),
        false => err(
            400,
            &format!("{e} (in the query with its range aggregations read as {query})"),
        ),
    })?;
    let expr = parse_expr(&query)?;
    if !matches!(
        expr.value_type(),
        parser::value::ValueType::Vector | parser::value::ValueType::Scalar
    ) {
        return Err(err(400, "a metric query must return numbers"));
    }
    validate_metric(&expr)?;
    Ok(MetricQuery { expr, aggs })
}

fn validate_metric(e: &Expr) -> Result<()> {
    match e {
        Expr::Aggregate(a) => {
            if let Some(m) = &a.modifier {
                let names = &m.labels().labels;
                if let Some(name) = names
                    .iter()
                    .enumerate()
                    .find(|(i, n)| names[..*i].contains(n))
                {
                    return Err(err(400, &format!("duplicate grouping label {:?}", name.1)));
                }
            }
            validate_metric(&a.expr)?;
            if let Some(p) = &a.param {
                validate_metric(p)?;
            }
        }
        Expr::VectorSelector(v) => {
            if !v.name.as_ref().is_some_and(|n| n.starts_with("__logql_")) {
                return Err(err(
                    400,
                    &format!(
                        "{e} is not a LogQL expression; select logs with a range aggregation such as count_over_time({{service_name=\"api\"}}[5m])"
                    ),
                ));
            }
        }
        Expr::MatrixSelector(_) => {
            return Err(err(400, &format!("{e} is not a LogQL expression")));
        }
        Expr::Subquery(_) => return Err(err(400, "subqueries are not supported in LogQL")),
        Expr::Binary(b) => {
            validate_metric(&b.lhs)?;
            validate_metric(&b.rhs)?;
        }
        Expr::Call(c) => {
            for arg in &c.args.args {
                validate_metric(arg)?;
            }
        }
        Expr::Paren(p) => validate_metric(&p.expr)?,
        Expr::Unary(u) => validate_metric(&u.expr)?,
        _ => {}
    }
    Ok(())
}

// A metric groups by streams and parsed labels. Per-record metadata is
// visible to the pipeline but only contributes to a series if the query uses it.
fn referenced_labels(expr: &Expr, names: &mut BTreeSet<String>) {
    match expr {
        Expr::Aggregate(a) => {
            if let Some(modifier) = &a.modifier {
                names.extend(modifier.labels().labels.iter().cloned());
            }
            referenced_labels(&a.expr, names);
            if let Some(param) = &a.param {
                referenced_labels(param, names);
            }
        }
        Expr::Binary(b) => {
            if let Some(modifier) = &b.modifier {
                if let Some(m) = &modifier.matching {
                    names.extend(m.labels().labels.iter().cloned());
                }
                if let Some(labels) = modifier.card.labels() {
                    names.extend(labels.labels.iter().cloned());
                }
            }
            referenced_labels(&b.lhs, names);
            referenced_labels(&b.rhs, names);
        }
        Expr::Call(f) => {
            for (i, arg) in f.args.args.iter().enumerate() {
                if let Expr::StringLiteral(lit) = arg.as_ref()
                    && ((f.func.name == "label_replace" && i == 3)
                        || (f.func.name == "label_join" && i >= 3))
                {
                    names.insert(lit.val.clone());
                }
                referenced_labels(arg, names);
            }
        }
        Expr::Paren(p) => referenced_labels(&p.expr, names),
        Expr::Unary(u) => referenced_labels(&u.expr, names),
        Expr::Subquery(s) => referenced_labels(&s.expr, names),
        _ => {}
    }
}

/// The labels a sum directly around a range aggregation keeps, by its index.
fn sum_by(expr: &Expr, out: &mut BTreeMap<usize, Vec<String>>) {
    let index = |e: &Expr| -> Option<usize> {
        let mut e = e;
        while let Expr::Paren(p) = e {
            e = &p.expr;
        }
        match e {
            Expr::VectorSelector(v) => v
                .name
                .as_deref()?
                .strip_prefix("__logql_")?
                .strip_suffix("__")?
                .parse()
                .ok(),
            _ => None,
        }
    };
    match expr {
        Expr::Aggregate(a) => {
            if a.op.to_string() == "sum" {
                let keep = match &a.modifier {
                    None => Some(vec![]),
                    Some(LabelModifier::Include(l)) => Some(l.labels.clone()),
                    Some(LabelModifier::Exclude(_)) => None,
                };
                if let (Some(keep), Some(i)) = (keep, index(&a.expr)) {
                    out.insert(i, keep);
                }
            }
            sum_by(&a.expr, out);
            if let Some(p) = &a.param {
                sum_by(p, out);
            }
        }
        Expr::Binary(b) => {
            sum_by(&b.lhs, out);
            sum_by(&b.rhs, out);
        }
        Expr::Call(c) => c.args.args.iter().for_each(|a| sum_by(a, out)),
        Expr::Paren(p) => sum_by(&p.expr, out),
        Expr::Unary(u) => sum_by(&u.expr, out),
        _ => {}
    }
}

fn additive(func: &str) -> bool {
    matches!(
        func,
        "count_over_time" | "rate" | "bytes_over_time" | "bytes_rate" | "sum_over_time"
    )
}

fn pick(labels: &Labels, names: &[String]) -> Labels {
    names
        .iter()
        .filter_map(|n| {
            labels
                .get(n)
                .filter(|v| !v.is_empty())
                .map(|v| (n.clone(), v.clone()))
        })
        .collect()
}

type Groups = indexmap::IndexMap<Labels, Vec<(i64, f64)>>;

struct Evaluator<'a> {
    db: &'a telemetry::Connection,
    id: &'a str,
    filters: &'a Query,
    times: Vec<i64>,
    referenced: BTreeSet<String>,
    sum_by: BTreeMap<usize, Vec<String>>,
    stats: &'a mut Stats,
    points: usize,
    label_bytes: i64,
    deadline: Instant,
    count_in_sql: bool,
}

#[cfg(test)]
static COUNTED: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);

fn gcd(mut a: i64, mut b: i64) -> i64 {
    while b != 0 {
        (a, b) = (b, a % b);
    }
    a
}

impl Evaluator<'_> {
    fn add_sample(
        &mut self,
        groups: &mut Groups,
        labels: Labels,
        sample: (i64, f64),
    ) -> Result<()> {
        if let Some(points) = groups.get_mut(&labels) {
            points.push(sample);
            return Ok(());
        }
        if groups.len() >= MAX_SERIES {
            return Err(err(
                400,
                &format!(
                    "the range aggregation produces more than {MAX_SERIES} series; aggregate it with sum by (service_name)"
                ),
            ));
        }
        self.label_bytes += labels
            .iter()
            .map(|(k, v)| (k.len() + v.len() + 2) as i64)
            .sum::<i64>();
        if self.label_bytes > MAX_BYTES {
            return Err(err(
                400,
                "metric labels exceed the query budget; aggregate with sum by (service_name) or drop unused labels",
            ));
        }
        groups.insert(labels, vec![sample]);
        Ok(())
    }

    fn series_labels(
        &self,
        idx: usize,
        func: &str,
        grouping: &Option<(bool, Vec<String>)>,
        line: &Line,
    ) -> Labels {
        if let Some((true, names)) = grouping {
            return pick(&line.labels, names);
        }
        if grouping.is_none()
            && additive(func)
            && let Some(keep) = self.sum_by.get(&idx)
        {
            return pick(&line.labels, keep);
        }
        let without = match grouping {
            Some((false, names)) => names.as_slice(),
            _ => &[],
        };
        line.labels
            .iter()
            .filter(|(k, _)| {
                !without.contains(k) && (line.cat(k) != Cat::Meta || self.referenced.contains(*k))
            })
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect()
    }

    fn eval(&mut self, idx: usize, agg: &mut Agg, out: &mut Series) -> Result<()> {
        let (range, offset) = (agg.range * MS, agg.offset * MS);
        let before = |t: i64, back: i64| {
            let at = t.checked_mul(MS).and_then(|t| t.checked_sub(back));
            at.ok_or_else(|| {
                err(
                    400,
                    "the log window is outside the nanosecond timestamp range",
                )
            })
        };
        let after = before(self.times[0], offset + range)?;
        let until = before(self.times[self.times.len() - 1], offset)?;
        let mut p = plan::plan(&agg.selector.matchers.matchers, &agg.pipeline.kinds);
        for (key, value) in self.filters {
            if key == "server_name" && !value.is_empty() && value != UNKNOWN_SERVICE {
                p.filter.conditions.push(plan::Condition {
                    field: Field::Service,
                    values: vec![value.clone()],
                    negate: false,
                });
            } else {
                p.exact = false;
            }
        }
        p.check_body_search(until - after)?;
        let step = if self.times.len() > 1 {
            (self.times[1] - self.times[0]) * MS
        } else {
            0
        };
        if self.count_in_sql
            && p.exact
            && agg.grouping.is_none()
            && step <= range
            && let Some(keep) = self.sum_by.get(&idx).cloned()
            && let Some(fields) = count_fields(&agg.func, &keep)
            && let Some(groups) = self.count(agg, &p, &keep, &fields, after)?
        {
            return self.evaluate_groups(idx, agg, groups, out);
        }
        let mut groups = Groups::new();
        let mut absent = vec![];
        let mut batch = vec![];
        let s = Scan {
            filter: &p.filter,
            after,
            until,
            order: Order::Unordered,
            limit: MAX_LINES + 1 - self.stats.lines.min(MAX_LINES),
        };
        let bytes = agg.func.starts_with("bytes_");
        let mut flush = |ev: &mut Self, batch: &mut Vec<Line>, groups: &mut Groups| -> Result<()> {
            agg.pipeline.run(batch)?;
            for mut line in batch.drain(..) {
                if let Some(label) = &agg.pipeline.unwrap {
                    line.remove(label);
                } else if bytes {
                    line.value = line.body.len() as f64;
                }
                if let Some(error) = line.labels.get("__error__") {
                    let mut message = format!("pipeline error: '{error}'");
                    if let Some(d) = line.labels.get("__error_details__") {
                        message.push_str(&format!(" ({d})"));
                    }
                    return Err(err(
                        400,
                        &format!(
                            "{message} for series: '{}'. Use a label filter to skip this error, as in | __error__=\"\"",
                            label_text(&line.of(Cat::Stream))
                        ),
                    ));
                }
                if agg.func == "absent_over_time" {
                    absent.push(line.at);
                    continue;
                }
                let labels = ev.series_labels(idx, &agg.func, &agg.grouping, &line);
                ev.add_sample(groups, labels, (line.at, line.value))?;
            }
            Ok(())
        };
        let (db, id, deadline) = (self.db, self.id, self.deadline);
        let filters = self.filters;
        let selector = agg.selector.clone();
        scan(db, id, &s, deadline, |r| {
            self.stats.add(1, r.body.len())?;
            if step > range && (r.at - after - 1).rem_euclid(step) >= range {
                return Ok(true);
            }
            if !r.matches_tags(filters) {
                return Ok(true);
            }
            let line = r.line();
            if !matches(&selector, &line.labels) {
                return Ok(true);
            }
            batch.push(line);
            if batch.len() >= BATCH {
                flush(self, &mut batch, &mut groups)?;
            }
            Ok(true)
        })?;
        flush(self, &mut batch, &mut groups)?;
        if agg.func == "absent_over_time" {
            return self.absent(idx, agg, absent, out);
        }
        self.evaluate_groups(idx, agg, groups, out)
    }

    /// Evaluates a counting range aggregation from line counts per bucket. The
    /// buckets are as wide as the largest duration both the range and the step
    /// are multiples of, so every window is a run of whole buckets.
    fn count(
        &mut self,
        agg: &Agg,
        p: &plan::Plan,
        keep: &[String],
        fields: &[Field],
        origin: i64,
    ) -> Result<Option<Groups>> {
        let range = agg.range * MS;
        let bucket = if self.times.len() > 1 {
            gcd(range, (self.times[1] - self.times[0]) * MS)
        } else {
            range
        };
        let last = self.times[self.times.len() - 1] * MS - agg.offset * MS;
        let q = plan::Count {
            filter: &p.filter,
            origin,
            until: last,
            bucket,
            group_by: fields,
            input_limit: MAX_LINES + 1 - self.stats.lines.min(MAX_LINES),
        };
        let Some(rows) = plan::count(self.db, self.id, &q)? else {
            return Ok(None);
        };
        #[cfg(test)]
        COUNTED.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        if rows.len() > MAX_CELLS {
            return Ok(None);
        }
        let bytes = agg.func.starts_with("bytes_");
        let mut groups = Groups::new();
        for row in rows {
            self.stats.add(row.count as usize, row.bytes as usize)?;
            let labels: Labels = keep
                .iter()
                .zip(fields)
                .zip(row.values)
                .map(|((name, f), v)| (name.clone(), plan::count_label(f, v)))
                .filter(|(_, v)| !v.is_empty())
                .collect();
            let value = if bytes { row.bytes } else { row.count } as f64;
            self.add_sample(&mut groups, labels, (origin + row.bucket * bucket, value))?;
        }
        Ok(Some(groups))
    }

    fn add_points(&mut self, n: usize) -> Result<()> {
        self.points += n;
        if self.points > MAX_POINTS {
            return Err(err(
                400,
                &format!(
                    "the range aggregations produce more than {MAX_POINTS} samples; shorten the range, raise the step or aggregate with sum by (...)"
                ),
            ));
        }
        Ok(())
    }

    fn evaluate_groups(
        &mut self,
        idx: usize,
        agg: &Agg,
        groups: Groups,
        out: &mut Series,
    ) -> Result<()> {
        for (mut labels, mut samples) in groups {
            if Instant::now() > self.deadline {
                return Err(err(504, TIMED_OUT));
            }
            samples.sort_by_key(|s| s.0);
            let points = windows::evaluate(
                &agg.func,
                agg.param,
                agg.range * MS,
                agg.offset * MS,
                &self.times,
                &samples,
            );
            self.add_points(points.len())?;
            if !points.is_empty() {
                labels.insert("__name__".into(), placeholder(idx));
                out.insert(labels, points);
            }
        }
        Ok(())
    }

    /// Answers 1 at every evaluation time whose window has no line, labelled
    /// with the selector's equality matchers, as Loki does.
    fn absent(
        &mut self,
        idx: usize,
        agg: &Agg,
        mut times: Vec<i64>,
        out: &mut Series,
    ) -> Result<()> {
        times.sort();
        let (range, offset) = (agg.range * MS, agg.offset * MS);
        let mut points = vec![];
        let mut lo = 0;
        for &t in &self.times {
            let end = t * MS - offset;
            while lo < times.len() && times[lo] <= end - range {
                lo += 1
            }
            if lo >= times.len() || times[lo] > end {
                points.push((t, 1.));
            }
        }
        if points.is_empty() {
            return Ok(());
        }
        self.add_points(points.len())?;
        let mut labels: Labels = agg
            .selector
            .matchers
            .matchers
            .iter()
            .filter(|m| m.op == promql_parser::label::MatchOp::Equal && !m.value.is_empty())
            .map(|m| (m.name.clone(), m.value.clone()))
            .collect();
        labels.insert("__name__".into(), placeholder(idx));
        out.insert(labels, points);
        Ok(())
    }
}

fn count_fields(func: &str, keep: &[String]) -> Option<Vec<Field>> {
    if !matches!(
        func,
        "count_over_time" | "rate" | "bytes_over_time" | "bytes_rate"
    ) || keep.len() > 8
    {
        return None;
    }
    keep.iter().map(|n| plan::sql_field(n)).collect()
}

/// Evaluates a LogQL metric query: its range aggregations over the logs, and
/// the PromQL around them over their series.
pub(super) fn evaluate(
    db: &telemetry::Connection,
    id: &str,
    q: &str,
    w: &Window,
    filters: &Query,
    dashboard: bool,
    stats: &mut Stats,
) -> Result<(Series, parser::value::ValueType)> {
    let mut mq = parse_metric(q, dashboard)?;
    evaluate_metric(db, id, &mut mq, w, filters, stats, true)
}

fn evaluate_metric(
    db: &telemetry::Connection,
    id: &str,
    mq: &mut MetricQuery,
    w: &Window,
    filters: &Query,
    stats: &mut Stats,
    count_in_sql: bool,
) -> Result<(Series, parser::value::ValueType)> {
    if !w.instant && (w.step < 1 || w.end < w.start || (w.end - w.start) * MS > MAX_RANGE) {
        return Err(err(400, "invalid LogQL time range or step"));
    }
    if !w.instant && (w.end - w.start) / w.step >= 11000 {
        return Err(err(
            400,
            "exceeded maximum resolution of 11000 points per timeseries",
        ));
    }
    let times: Vec<i64> = if w.instant {
        vec![w.end]
    } else {
        (w.start..=w.end).step_by(w.step as usize).collect()
    };
    let mut referenced = BTreeSet::new();
    referenced_labels(&mq.expr, &mut referenced);
    let mut sums = BTreeMap::new();
    sum_by(&mq.expr, &mut sums);
    let mut ev = Evaluator {
        db,
        id,
        filters,
        times,
        referenced,
        sum_by: sums,
        stats,
        points: 0,
        label_bytes: 0,
        deadline: Instant::now() + w.timeout,
        count_in_sql,
    };
    let deadline = ev.deadline;
    let mut series = Series::new();
    for (idx, agg) in mq.aggs.iter_mut().enumerate() {
        ev.eval(idx, agg, &mut series)?;
    }
    let window = Window {
        lookback: 1,
        start: if w.instant { w.end } else { w.start },
        step: if w.instant { 1 } else { w.step },
        timeout: deadline.saturating_duration_since(Instant::now()),
        ..w.clone()
    };
    let ty = mq.expr.value_type();
    let (data, _, _) = engine::evaluate(
        db,
        id,
        &mq.expr,
        Some(series),
        &window,
        &Query::new(),
        &Registry::new(),
    )
    .map_err(|e| match e.status() {
        503 => err(504, TIMED_OUT),
        422 => err(400, &e.message()),
        _ => e,
    })?;
    let mut result = Series::new();
    for (mut labels, points) in data {
        labels.remove("__name__");
        result.entry(labels).or_default().extend(points);
    }
    Ok((result, ty))
}

/// Replaces $__auto, which Grafana's Loki data source sets to the interval.
pub(super) fn expand_auto(query: &str) -> String {
    Regex::new(r"\$(__auto\b|\{__auto\})")
        .unwrap()
        .replace_all(query, "$$__interval")
        .into_owned()
}

/// Checks a dashboard query with its variables expanded: a widget charts
/// numbers, so it must be a metric query.
pub fn validate_widget(query: &str) -> Result<()> {
    if query.trim().is_empty() {
        return Err(validation("a LogQL source needs a query"));
    }
    if query.len() > 16384 {
        return Err(validation("LogQL: the query is too long"));
    }
    parse_metric(&expand(&expand_auto(query), 60000, 3600000), true)
        .map(|_| ())
        .map_err(|e| validation(&format!("LogQL: {}", e.message())))
}

/// Reads a timestamp the ways Loki does: nanoseconds since the epoch, seconds
/// when it has ten digits or fewer, fractional seconds, or RFC 3339.
pub(super) fn nanos(raw: &str) -> Result<i64> {
    let bad = || err(400, &format!("cannot parse {raw:?} to a valid timestamp"));
    let total: i128 = if let Some((whole, frac)) = raw.split_once('.')
        && !raw.contains('T')
    {
        let sec: i64 = whole
            .parse()
            .map_err(|_| err(400, &format!("invalid fractional seconds {raw:?}")))?;
        if frac.is_empty() || frac.len() > 9 || !frac.bytes().all(|b| b.is_ascii_digit()) {
            return Err(err(400, &format!("invalid fractional seconds {raw:?}")));
        }
        let mut ns: i128 = format!("{frac:0<9}").parse().map_err(|_| bad())?;
        if whole.starts_with('-') {
            ns = -ns;
        }
        sec as i128 * 1_000_000_000 + ns
    } else if let Ok(n) = raw.parse::<i64>() {
        if raw.trim_start_matches(['+', '-']).len() <= 10 {
            n as i128 * 1_000_000_000
        } else {
            n as i128
        }
    } else {
        DateTime::parse_from_rfc3339(raw)
            .map_err(|_| bad())?
            .timestamp_nanos_opt()
            .ok_or_else(|| err(400, &format!("timestamp {raw:?} outside nanosecond range")))?
            as i128
    };
    i64::try_from(total)
        .map_err(|_| err(400, &format!("timestamp {raw:?} outside nanosecond range")))
}

/// Field detection reads JSON and logfmt fields too.
fn detect_fields(line: &mut Line) {
    if line.body.trim().starts_with('{') {
        parse::json_line(line)
    } else if line.body.contains('=') {
        parse::logfmt_line(line)
    }
}

pub(super) struct Metadata<'a> {
    pub selectors: Vec<VectorSelector>,
    pub start: i64,
    pub end: i64,
    pub id: &'a str,
}

const SAMPLE_SLICES: i64 = 8;
const SAMPLE_LINES: usize = 500;
const SAMPLE_READS: usize = 50_000;

impl Metadata<'_> {
    /// The newest lines of each of a few slices of the range, so that a label
    /// seen only early in it is still found.
    fn sample(&self, db: &telemetry::Connection, detect: bool) -> Result<Vec<Line>> {
        let deadline = Instant::now() + TIMEOUT;
        let mut out = vec![];
        let mut budget = MAX_BYTES;
        let all = [None];
        let selectors: Vec<Option<&VectorSelector>> = if self.selectors.is_empty() {
            all.to_vec()
        } else {
            self.selectors.iter().map(Some).collect()
        };
        for selector in selectors {
            let matchers = selector.map_or(&[][..], |s| &s.matchers.matchers[..]);
            let p = plan::plan(matchers, &[]);
            let slice = (self.end - self.start) / SAMPLE_SLICES;
            for i in 0..SAMPLE_SLICES {
                let hi = self.end - i * slice;
                let lo = if i == SAMPLE_SLICES - 1 {
                    self.start
                } else {
                    hi - slice
                };
                if hi <= lo {
                    continue;
                }
                let s = Scan {
                    filter: &p.filter,
                    after: lo - 1,
                    until: hi - 1,
                    order: Order::Descending,
                    limit: if p.exact { SAMPLE_LINES } else { 0 },
                };
                let (mut kept, mut read) = (0, 0);
                scan(db, self.id, &s, deadline, |r| {
                    read += 1;
                    if read > SAMPLE_READS {
                        return Ok(false);
                    }
                    let mut line = r.line();
                    if selector.is_some_and(|s| !matches(s, &line.labels)) {
                        return Ok(true);
                    }
                    if detect {
                        detect_fields(&mut line);
                    }
                    line.body = String::new();
                    charge(&mut budget, "", &line.labels)?;
                    out.push(line);
                    kept += 1;
                    Ok(kept < SAMPLE_LINES)
                })?;
            }
        }
        Ok(out)
    }

    pub fn answer(&self, db: &telemetry::Connection, endpoint: &str) -> Result<Value> {
        Ok(match endpoint {
            "index/stats" => self.stats(db)?,
            "detected_fields" => {
                let mut fields = BTreeMap::<String, BTreeSet<String>>::new();
                for line in self.sample(db, true)? {
                    for (k, v) in &line.labels {
                        if line.cat(k) != Cat::Stream && !reserved(k) {
                            fields.entry(k.clone()).or_default().insert(v.clone());
                        }
                    }
                }
                let fields: Vec<_> = fields
                    .into_iter()
                    .map(|(k, v)| json!({"label":k,"type":field_type(&v),"cardinality":v.len()}))
                    .collect();
                json!({"fields":fields,"limit":fields.len()})
            }
            "series" => {
                let set: BTreeSet<Labels> = self
                    .sample(db, false)?
                    .iter()
                    .map(|l| l.of(Cat::Stream))
                    .collect();
                json!({"status":"success","data":set})
            }
            "labels" | "label" => {
                let mut names = BTreeSet::new();
                for line in self.sample(db, false)? {
                    for k in line.labels.keys() {
                        if line.cat(k) == Cat::Stream || k == "detected_level" {
                            names.insert(k.clone());
                        }
                    }
                }
                json!({"status":"success","data":names})
            }
            _ => {
                let name = endpoint.split('/').nth(1).unwrap_or_default();
                let values: BTreeSet<String> = self
                    .sample(db, false)?
                    .into_iter()
                    .filter_map(|mut l| l.labels.remove(name))
                    .filter(|v| !v.is_empty())
                    .collect();
                json!({"status":"success","data":values})
            }
        })
    }

    /// Estimates what a query over the selectors reads: its lines and their
    /// bytes, counted per service. Matchers SQL cannot apply are left out.
    fn stats(&self, db: &telemetry::Connection) -> Result<Value> {
        let span = self.end - self.start;
        if span <= 0 {
            return Ok(json!({"streams":0,"chunks":0,"bytes":0,"entries":0}));
        }
        let filter = plan::Filter {
            alternatives: self
                .selectors
                .iter()
                .map(|s| plan::plan(&s.matchers.matchers, &[]).filter.conditions)
                .collect(),
            ..Default::default()
        };
        let q = plan::Count {
            filter: &filter,
            origin: self.start - 1,
            until: self.end - 1,
            bucket: span,
            group_by: &[Field::Service],
            input_limit: MAX_LINES + 1,
        };
        let deadline = Instant::now() + TIMEOUT;
        let rows = plan::count(db, self.id, &q);
        if Instant::now() > deadline {
            return Err(err(504, TIMED_OUT));
        }
        let rows = rows?.ok_or_else(|| {
            err(
                400,
                "index stats exceed the group size budget; narrow the selector",
            )
        })?;
        if rows.len() > MAX_CELLS {
            return Err(err(
                400,
                &format!("index stats exceed {MAX_CELLS} service groups; narrow the selector"),
            ));
        }
        let (mut entries, mut bytes, mut streams) = (0i64, 0i64, 0i64);
        let mut unknown = false;
        for row in rows {
            entries += row.count;
            bytes += row.bytes;
            if plan::count_label(&Field::Service, row.values[0].clone()) == UNKNOWN_SERVICE {
                if unknown {
                    continue;
                }
                unknown = true;
            }
            streams += 1;
        }
        if entries > MAX_LINES as i64 {
            return Err(err(
                400,
                &format!(
                    "index stats exceed {MAX_LINES} log lines; narrow the selector or shorten the range"
                ),
            ));
        }
        Ok(json!({"streams":streams,"chunks":streams,"bytes":bytes,"entries":entries}))
    }
}

fn field_type(values: &BTreeSet<String>) -> &'static str {
    if values.iter().all(|v| v.parse::<i64>().is_ok()) {
        "int"
    } else if values.iter().all(|v| parse::go_float(v).is_some()) {
        "float"
    } else if values.iter().all(|v| {
        matches!(
            v.as_str(),
            "1" | "0"
                | "t"
                | "T"
                | "true"
                | "True"
                | "TRUE"
                | "f"
                | "F"
                | "false"
                | "False"
                | "FALSE"
        )
    }) {
        "boolean"
    } else if values.iter().all(|v| parse_duration(v).is_ok()) {
        "duration"
    } else {
        "string"
    }
}

#[cfg(all(test, not(any(feature = "duckdb", feature = "pgch"))))]
mod tests {
    use super::*;

    fn store() -> (tempfile::TempDir, telemetry::Connection) {
        let dir = tempfile::tempdir().unwrap();
        let db = telemetry::open(dir.path().join("t.db").to_str().unwrap()).unwrap();
        let mut seed = 7u64;
        let mut next = move |n: u64| {
            seed = seed
                .wrapping_mul(6364136223846793005)
                .wrapping_add(1442695040888963407);
            (seed >> 33) % n
        };
        let mut statement = db.prepare("INSERT INTO log_records(id,project_id,timestamp,trace_id,span_id,trace_flags,severity_text,severity_number,service_name,body,resource_schema_url,resource_attributes,scope_schema_url,scope_name,scope_version,scope_attributes,log_attributes) VALUES(?,?,?,'','',0,?,?,?,?,'',?,'','s','',?,?)").unwrap();
        for i in 0..3000u64 {
            let at = 1_700_000_000_000_000_000 + i as i64 * 97_123_457 + next(1000) as i64;
            let service = ["api", "web", ""][next(3) as usize];
            let region = ["North", "South", ""][next(3) as usize];
            let attrs = json!({"region": region}).to_string();
            let (resource, log) = if next(2) == 0 {
                (attrs.clone(), "{}".to_string())
            } else {
                ("{}".to_string(), attrs)
            };
            statement
                .execute(rusqlite::params![
                    uuid::Uuid::new_v4().to_string(),
                    "p",
                    stamp(DateTime::from_timestamp_nanos(at)),
                    ["", "warn", "ERROR"][next(3) as usize],
                    next(24) as i64,
                    service,
                    "x".repeat(next(40) as usize) + if next(4) == 0 { "needle" } else { "" },
                    resource,
                    "{}",
                    log,
                ])
                .unwrap();
        }
        drop(statement);
        (dir, db)
    }

    fn run(db: &telemetry::Connection, q: &str, w: &Window, in_sql: bool) -> Series {
        let mut mq = parse_metric(q, false).unwrap();
        let mut stats = Stats::default();
        evaluate_metric(db, "p", &mut mq, w, &Query::new(), &mut stats, in_sql)
            .unwrap()
            .0
    }

    fn mq_range(q: &str) -> i64 {
        parse_metric(q, false)
            .unwrap()
            .aggs
            .iter()
            .map(|a| a.range)
            .min()
            .unwrap()
    }

    #[test]
    fn sql_count_matches_the_line_by_line_count() {
        let (_dir, db) = store();
        let queries = [
            r#"sum(count_over_time({detected_level=~".+"}[1m]))"#,
            r#"sum by (detected_level) (count_over_time({service_name=~"api|web"} [37s]))"#,
            r#"sum by (service_name, region) (bytes_over_time({region!="x", service_name=~"api|web|unknown_service"} |= "needle" [90s]))"#,
            r#"sum by (region) (rate({detected_level=~"warn|error"} != "needle" [2m] offset 10s))"#,
            r#"sum by (service_name) (bytes_rate({service_name="unknown_service"} [45s]))"#,
            r#"sum(count_over_time({service_name="api", region="North"} [1m])) / sum(count_over_time({detected_level=~".+"}[1m]))"#,
        ];
        let start = 1_700_000_000_000;
        for (step, range_end) in [(15_000, 300_000), (60_000, 290_000), (7_000, 200_000)] {
            let w = Window {
                instant: false,
                lookback: 1,
                timeout: TIMEOUT,
                start,
                end: start + range_end,
                step,
            };
            for q in queries {
                let lines = run(&db, q, &w, false);
                let before = COUNTED.load(std::sync::atomic::Ordering::Relaxed);
                let counted = run(&db, q, &w, true);
                let range = mq_range(q);
                assert_eq!(
                    COUNTED.load(std::sync::atomic::Ordering::Relaxed) > before,
                    step <= range,
                    "{q}"
                );
                assert!(!lines.is_empty(), "{q}");
                assert_eq!(
                    lines.into_iter().collect::<BTreeMap<_, _>>(),
                    counted.into_iter().collect::<BTreeMap<_, _>>(),
                    "{q} at step {step}"
                );
            }
        }
    }

    #[test]
    fn count_path_is_taken_only_when_sql_selects_exactly() {
        let exact = |q: &str| {
            let mq = parse_metric(q, false).unwrap();
            let agg = &mq.aggs[0];
            plan::plan(&agg.selector.matchers.matchers, &agg.pipeline.kinds).exact
        };
        assert!(exact(
            r#"sum(count_over_time({service_name="a"} |= "x" != "y" | detected_level="error" [1m]))"#
        ));
        assert!(!exact(
            r#"sum(count_over_time({service_name="a"} | json [1m]))"#
        ));
        assert!(!exact(r#"sum(count_over_time({host_name="a"} [1m]))"#));
        assert!(!exact(
            r#"sum(count_over_time({service_name=~"a.*"} [1m]))"#
        ));
        assert!(exact(
            r#"sum(count_over_time({service_name="a"} | drop __error__ [1m]))"#
        ));
    }

    #[test]
    fn labels_follow_go() {
        let mut l = Record {
            at: 0,
            service: String::new(),
            body: String::new(),
            trace_id: "t1".into(),
            span_id: String::new(),
            scope_name: String::new(),
            severity_text: String::new(),
            severity_number: 0,
            resource: [
                ("trace.id".into(), "r".into()),
                ("__error__".into(), "e".into()),
                ("é".into(), "u".into()),
            ]
            .into(),
            log: Labels::new(),
            scope: Labels::new(),
        }
        .line();
        assert_eq!(l.labels["service_name"], "unknown_service");
        assert_eq!(l.labels["trace_id"], "t1");
        assert_eq!(l.labels["__error___extracted"], "e");
        assert_eq!(l.labels["__"], "u");
        assert!(!l.labels.contains_key("severity_number"));
        l.set_parsed("a", "1".into());
        l.set_parsed("a", "2".into());
        assert_eq!(l.labels["a"], "2");
        l.set_parsed("trace_id", "x".into());
        assert_eq!(l.labels["trace_id_extracted"], "x");
        l.set_parsed("a", String::new());
        assert!(!l.labels.contains_key("a"));
    }
}

#[cfg(all(test, not(any(feature = "duckdb", feature = "pgch"))))]
mod limits {
    use super::*;

    #[test]
    fn series_and_line_budgets() {
        let dir = tempfile::tempdir().unwrap();
        let mut db = telemetry::open(dir.path().join("t.db").to_str().unwrap()).unwrap();
        let tx = db.transaction().unwrap();
        {
            let mut statement = tx.prepare("INSERT INTO log_records(id,project_id,timestamp,trace_id,span_id,trace_flags,severity_text,severity_number,service_name,body,resource_schema_url,resource_attributes,scope_schema_url,scope_name,scope_version,scope_attributes,log_attributes) VALUES(?,'p',?,'','',0,'',9,'api','x','',?,'','s','','{}','{}')").unwrap();
            for i in 0..=MAX_SERIES as i64 {
                statement
                    .execute(rusqlite::params![
                        i.to_string(),
                        stamp(DateTime::from_timestamp_nanos(
                            1_700_000_000_000_000_000 + i * 1000
                        )),
                        json!({"host": i.to_string()}).to_string(),
                    ])
                    .unwrap();
            }
        }
        tx.commit().unwrap();
        let w = Window {
            instant: true,
            lookback: 1,
            timeout: TIMEOUT,
            start: 1_700_000_000_100,
            end: 1_700_000_000_100,
            step: 1,
        };
        let run = |q: &str| {
            let mut mq = parse_metric(q, false).unwrap();
            evaluate_metric(
                &db,
                "p",
                &mut mq,
                &w,
                &Query::new(),
                &mut Stats::default(),
                true,
            )
        };
        let e = run(r#"count_over_time({service_name="api"}[1m])"#).unwrap_err();
        assert!(e.message().contains("more than 50000 series"), "{e}");
        let (sum, _) =
            run(r#"sum by (service_name) (count_over_time({service_name="api"}[1m]))"#).unwrap();
        assert_eq!(sum.values().next().unwrap()[0].1, (MAX_SERIES + 1) as f64);
        let mut stats = Stats::default();
        assert!(stats.add(MAX_LINES, 0).is_ok());
        assert_eq!(stats.add(1, 0).unwrap_err().status(), 400);
    }
}
