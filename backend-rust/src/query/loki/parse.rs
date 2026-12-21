use super::*;
use promql_parser::label::Matcher;
use std::sync::LazyLock;

fn fields(raw: &str) -> Result<Vec<(&str, String)>> {
    if raw.trim().is_empty() {
        return Ok(vec![]);
    }
    stages::list(raw)?
        .into_iter()
        .map(|item| {
            let (key, path) = if let Some((key, value)) = item.split_once('=') {
                (key.trim(), stages::literal(value.trim())?)
            } else {
                (item, item.to_string())
            };
            if key.is_empty() || escaped(key) != key {
                return Err(invalid());
            }
            Ok((key, path))
        })
        .collect()
}
enum Part {
    Key(String),
    Index(usize),
}
fn path(mut input: &str) -> Result<Vec<Part>> {
    static SEGMENT: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r#"^(?:\.?([\w-]+)|\[(\d+)\]|\[("(?:[^"\\]|\\.)*")\])"#).unwrap()
    });
    let mut parts = vec![];
    while !input.is_empty() {
        let cap = SEGMENT.captures(input).ok_or_else(invalid)?;
        parts.push(if let Some(k) = cap.get(1) {
            Part::Key(k.as_str().to_string())
        } else if let Some(i) = cap.get(2) {
            Part::Index(i.as_str().parse().map_err(|_| invalid())?)
        } else {
            Part::Key(stages::literal(&cap[3])?)
        });
        input = &input[cap[0].len()..]
    }
    Ok(parts)
}

fn scalar(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        Value::Null => String::new(),
        other => other.to_string(),
    }
}

/// Decodes a line that must hold exactly one JSON object, recording why not.
fn object(line: &mut Line) -> Option<serde_json::Map<String, Value>> {
    match crate::go_json::from_str::<Value>(&line.body) {
        Ok(Value::Object(obj)) => Some(obj),
        Ok(_) => {
            line.set_err("JSONParserErr", "the line is not a JSON object");
            None
        }
        Err(e) => {
            let first = line.body.trim_start().chars().next();
            let detail = match first {
                None => "unexpected end of JSON input".to_string(),
                Some('{' | '[' | '"' | 't' | 'f' | 'n' | '-' | '0'..='9') => e.to_string(),
                Some(c) => format!("invalid character {c:?} looking for beginning of value"),
            };
            line.set_err("JSONParserErr", &detail);
            None
        }
    }
}

fn flatten(prefix: &str, obj: &serde_json::Map<String, Value>, line: &mut Line) {
    let mut keys: Vec<_> = obj.keys().collect();
    keys.sort();
    for k in keys {
        let mut name = escape_label(k);
        if !prefix.is_empty() {
            name = format!("{prefix}_{name}");
        }
        match &obj[k] {
            Value::Object(inner) => flatten(&name, inner, line),
            Value::Array(_) | Value::Null => {}
            v => line.set_parsed(&name, scalar(v)),
        }
    }
}

/// The JSON parser without parameters, as field detection runs it.
pub fn json_line(line: &mut Line) {
    if let Some(obj) = object(line) {
        flatten("", &obj, line)
    }
}

pub fn json(raw: &str, unpack: bool) -> Result<Apply> {
    let queries = fields(raw)?
        .into_iter()
        .map(|(k, s)| Ok((k.to_string(), path(&s)?)))
        .collect::<Result<Vec<_>>>()?;
    Ok(Box::new(move |rows: &mut Vec<Line>| {
        for line in rows {
            let Some(obj) = object(line) else { continue };
            if unpack {
                let mut keys: Vec<_> = obj.keys().collect();
                keys.sort();
                for k in keys {
                    if let Value::String(s) = &obj[k] {
                        if k == "_entry" {
                            line.body = s.clone()
                        } else {
                            line.set_parsed(&escape_label(k), s.clone())
                        }
                    }
                }
            } else if queries.is_empty() {
                flatten("", &obj, line)
            } else {
                let value = Value::Object(obj);
                for (name, path) in &queries {
                    let found = path.iter().try_fold(&value, |v, p| match (p, v) {
                        (Part::Key(k), Value::Object(o)) => o.get(k),
                        (Part::Index(i), Value::Array(a)) => a.get(*i),
                        _ => None,
                    });
                    if let Some(v) = found {
                        line.set_parsed(name, scalar(v))
                    }
                }
            }
        }
        Ok(())
    }))
}

/// Reads key=value pairs. Outside strict mode a malformed pair is skipped, and
/// the pairs read up to it and after it are kept; in strict mode the pairs read
/// before the error are kept.
fn logfmt_pairs(line: &str, strict: bool) -> (Vec<(String, String)>, Option<String>) {
    let b = line.as_bytes();
    let mut pairs = vec![];
    let mut i = 0;
    while i < b.len() {
        while i < b.len() && b[i] <= b' ' {
            i += 1
        }
        if i >= b.len() {
            break;
        }
        let start = i;
        while i < b.len() && b[i] != b'=' && b[i] > b' ' && b[i] != b'"' {
            i += 1
        }
        let key = &line[start..i];
        if key.is_empty() || i < b.len() && b[i] == b'"' {
            if strict {
                return (pairs, Some(format!("unexpected character at position {i}")));
            }
            while i < b.len() && b[i] > b' ' {
                i += 1
            }
            continue;
        }
        if i >= b.len() || b[i] <= b' ' {
            pairs.push((key.to_string(), String::new()));
            continue;
        }
        i += 1;
        if i < b.len() && b[i] == b'"' {
            let mut end = i + 1;
            while end < b.len() && b[end] != b'"' {
                if b[end] == b'\\' {
                    end += 1
                }
                end += 1
            }
            if end >= b.len() {
                if strict {
                    return (pairs, Some(format!("unterminated quoted value for {key}")));
                }
                break;
            }
            let quoted = &line[i..=end];
            i = end + 1;
            match crate::go_json::from_str::<String>(quoted) {
                Ok(value) => pairs.push((key.to_string(), value)),
                Err(_) if strict => {
                    return (pairs, Some(format!("invalid quoted value for {key}")));
                }
                Err(_) => {}
            }
            continue;
        }
        let vstart = i;
        while i < b.len() && b[i] > b' ' {
            i += 1
        }
        pairs.push((key.to_string(), line[vstart..i].to_string()));
    }
    (pairs, None)
}

/// The logfmt parser without parameters, as field detection runs it.
pub fn logfmt_line(line: &mut Line) {
    let (pairs, error) = logfmt_pairs(&line.body, false);
    if let Some(e) = error {
        line.set_err("LogfmtParserErr", &e);
    }
    for (k, v) in pairs {
        if !v.is_empty() {
            line.set_parsed(&escape_label(&k), v)
        }
    }
}

pub fn logfmt(mut raw: &str) -> Result<Apply> {
    let mut strict = false;
    let mut keep = false;
    while raw.starts_with("--") {
        let (arg, next) = raw.split_once(char::is_whitespace).unwrap_or((raw, ""));
        match arg {
            "--strict" => strict = true,
            "--keep-empty" => keep = true,
            _ => return Err(invalid()),
        }
        raw = next.trim();
    }
    let params: Vec<(String, String)> = fields(raw)?
        .into_iter()
        .map(|(k, v)| (k.to_string(), v))
        .collect();
    Ok(Box::new(move |rows: &mut Vec<Line>| {
        for line in rows {
            let (pairs, error) = logfmt_pairs(&line.body, strict);
            if let Some(e) = error {
                line.set_err("LogfmtParserErr", &e);
            }
            if params.is_empty() {
                for (k, v) in pairs {
                    if keep || !v.is_empty() {
                        line.set_parsed(&escape_label(&k), v)
                    }
                }
            } else {
                for (name, key) in &params {
                    for (k, v) in &pairs {
                        if k == key {
                            line.set_parsed(name, v.clone())
                        }
                    }
                }
            }
        }
        Ok(())
    }))
}

/// Go's `strconv.ParseFloat`, which reads NaN only unsigned and refuses a number past the f64 range.
pub(super) fn go_float(s: &str) -> Option<f64> {
    let f = s.parse::<f64>().ok()?;
    let word = s.trim_start_matches(['+', '-']);
    let refused = if f.is_nan() {
        word.len() != s.len()
    } else {
        f.is_infinite()
            && !word.eq_ignore_ascii_case("inf")
            && !word.eq_ignore_ascii_case("infinity")
    };
    (!refused).then_some(f)
}

#[derive(Clone, Copy)]
pub(super) enum Kind {
    Number,
    Bytes,
    Duration,
}
impl Kind {
    fn number(self, raw: &str) -> Option<f64> {
        let s = raw.trim();
        match self {
            Self::Number => go_float(s),
            Self::Bytes => {
                let i = s.find(char::is_alphabetic).unwrap_or(s.len());
                let x = s[..i].trim().parse::<f64>().ok()?;
                let units = s[i..].to_ascii_lowercase();
                let exponent = ["", "k", "m", "g", "t", "p", "e"]
                    .iter()
                    .position(|v| *v == units.trim_end_matches('b').trim_end_matches('i'))?;
                let base: f64 = if units.contains('i') { 1024. } else { 1000. };
                Some((x * base.powi(exponent as i32)).trunc())
            }
            Self::Duration => {
                static CHUNK: LazyLock<Regex> =
                    LazyLock::new(|| Regex::new(r"^([0-9.]+)(ns|us|µs|ms|s|m|h|d|w|y)").unwrap());
                let mut value = 0.;
                let mut rest = s.trim_start_matches(['-', '+']);
                if rest.is_empty() {
                    return None;
                }
                while !rest.is_empty() {
                    let cap = CHUNK.captures(rest)?;
                    value += cap[1].parse::<f64>().ok()?
                        * match &cap[2] {
                            "ns" => 1e-9,
                            "us" | "µs" => 1e-6,
                            "ms" => 1e-3,
                            "s" => 1.,
                            "m" => 60.,
                            "h" => 3600.,
                            "d" => 86400.,
                            "w" => 604800.,
                            _ => 31536000.,
                        };
                    rest = &rest[cap[0].len()..]
                }
                Some(if s.starts_with('-') { -value } else { value })
            }
        }
    }
}

/// Parses the label of `| unwrap`, which the range aggregation removes once
/// its value is read.
pub fn unwrap_label(label: &str) -> Result<String> {
    let key = match label.split_once('(') {
        Some((_, arg)) => arg.strip_suffix(')').ok_or_else(invalid)?.trim(),
        None => label,
    };
    if key.is_empty() || escaped(key) != key {
        return Err(invalid());
    }
    Ok(key.into())
}

pub fn unwrap(label: &str) -> Result<Apply> {
    let kind = match label.split_once('(') {
        Some((op, _)) => match op.trim() {
            "duration" | "duration_seconds" => Kind::Duration,
            "bytes" => Kind::Bytes,
            _ => return Err(invalid()),
        },
        None => Kind::Number,
    };
    let key = unwrap_label(label)?;
    Ok(Box::new(move |rows: &mut Vec<Line>| {
        for l in rows {
            match l.labels.get(&key) {
                None => l.set_err(
                    "SampleExtractionErr",
                    &format!("the label {key} is missing"),
                ),
                Some(v) => match kind.number(v) {
                    Some(n) => l.value = n,
                    None => {
                        let detail = format!("cannot convert {v:?}");
                        l.set_err("SampleExtractionErr", &detail)
                    }
                },
            }
        }
        Ok(())
    }))
}

pub(super) enum Condition {
    Number(String, String, Kind, f64),
    Text(String, VectorSelector),
    Pair(Box<Condition>, Box<Condition>, bool),
}
impl Condition {
    pub fn parse(s: &str) -> Result<Self> {
        let mut level = 0;
        let mut quote = None;
        let mut escape = false;
        for (i, c) in s.char_indices() {
            if escape {
                escape = false;
                continue;
            }
            if let Some(q) = quote {
                if c == q {
                    quote = None
                } else if c == '\\' && q == '"' {
                    escape = true
                }
                continue;
            }
            match c {
                '"' | '`' => quote = Some(c),
                '(' => level += 1,
                ')' => level -= 1,
                ' ' | ',' if level == 0 => {
                    for sep in [" or ", " and ", ","] {
                        if let Some(rest) = s[i..].strip_prefix(sep) {
                            return Ok(Self::Pair(
                                Box::new(Self::parse(s[..i].trim())?),
                                Box::new(Self::parse(rest.trim())?),
                                sep != " or ",
                            ));
                        }
                    }
                }
                _ => {}
            }
        }
        if let Some(inner) = s.strip_prefix('(').and_then(|v| v.strip_suffix(')')) {
            return Self::parse(inner.trim());
        }
        static TERM: LazyLock<Regex> = LazyLock::new(|| {
            Regex::new(r"^([a-zA-Z_][a-zA-Z_0-9]*)\s*(>=|<=|==|=~|!~|!=|>|<|=)\s*(.+)$").unwrap()
        });
        let cap = TERM.captures(s).ok_or_else(invalid)?;
        if cap[3].starts_with(['"', '`']) {
            let text = stages::literal(&cap[3])?;
            let op = if &cap[2] == "==" { "=" } else { &cap[2] };
            if matches!(op, ">" | "<" | ">=" | "<=") {
                return Err(err(
                    400,
                    &format!("{op} compares numbers, durations or sizes, not the string {text:?}"),
                ));
            }
            let matcher = selector(&format!("log_line{{{}{}{}}}", &cap[1], op, json!(text)))?;
            return Ok(Self::Text(cap[1].to_owned(), matcher));
        }
        let kind = if cap[3].ends_with(['B', 'b']) {
            Kind::Bytes
        } else if cap[3].parse::<f64>().is_ok() {
            Kind::Number
        } else {
            Kind::Duration
        };
        Ok(Self::Number(
            cap[1].into(),
            cap[2].into(),
            kind,
            kind.number(&cap[3]).ok_or_else(invalid)?,
        ))
    }
    pub fn compares_numbers(&self) -> bool {
        match self {
            Self::Number(..) => true,
            Self::Text(..) => false,
            Self::Pair(a, b, _) => a.compares_numbers() || b.compares_numbers(),
        }
    }
    /// The string matchers of a filter that only joins them with and.
    pub fn conjunction(&self) -> Option<Vec<&Matcher>> {
        match self {
            Self::Number(..) | Self::Pair(_, _, false) => None,
            Self::Text(_, v) => Some(v.matchers.matchers.iter().collect()),
            Self::Pair(a, b, true) => {
                let mut out = a.conjunction()?;
                out.extend(b.conjunction()?);
                Some(out)
            }
        }
    }
    fn matches(&self, l: &mut Line) -> bool {
        match self {
            Self::Text(k, v) => v
                .matchers
                .matchers
                .iter()
                .all(|m| m.is_match(l.labels.get(k).map_or("", String::as_str))),
            Self::Pair(a, b, true) => a.matches(l) && b.matches(l),
            Self::Pair(a, b, false) => a.matches(l) || b.matches(l),
            Self::Number(k, op, kind, rhs) => {
                if l.labels.contains_key("__error__") {
                    return true;
                }
                let Some(raw) = l.labels.get(k) else {
                    return false;
                };
                let Some(n) = kind.number(raw) else {
                    let detail = format!("cannot convert {raw:?}");
                    l.set_err("LabelFilterErr", &detail);
                    return true;
                };
                match op.as_str() {
                    ">=" => n >= *rhs,
                    "<=" => n <= *rhs,
                    ">" => n > *rhs,
                    "<" => n < *rhs,
                    "!=" => n != *rhs,
                    _ => n == *rhs,
                }
            }
        }
    }
}
pub fn filter(condition: Condition) -> Apply {
    Box::new(move |rows: &mut Vec<Line>| {
        rows.retain_mut(|l| condition.matches(l));
        Ok(())
    })
}
