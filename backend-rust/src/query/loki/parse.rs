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

/// go-humanize's ParseBytes: digits, dots and commas, then a size name such as kb, KiB or M.
fn go_bytes(s: &str) -> std::result::Result<f64, String> {
    let end = s
        .find(|c: char| !(c.is_numeric() || c == '.' || c == ','))
        .unwrap_or(s.len());
    let f = parse_float(&s[..end].replace(',', ""))?;
    let unit = s[end..].trim().to_lowercase();
    let size: f64 = match unit.as_str() {
        "" | "b" => 1.,
        "k" | "kb" => 1e3,
        "ki" | "kib" => 1024.,
        "m" | "mb" => 1e6,
        "mi" | "mib" => 1024f64.powi(2),
        "g" | "gb" => 1e9,
        "gi" | "gib" => 1024f64.powi(3),
        "t" | "tb" => 1e12,
        "ti" | "tib" => 1024f64.powi(4),
        "p" | "pb" => 1e15,
        "pi" | "pib" => 1024f64.powi(5),
        "e" | "eb" => 1e18,
        "ei" | "eib" => 1024f64.powi(6),
        _ => return Err(format!("unhandled size name: {unit}")),
    };
    let n = f * size;
    if n >= u64::MAX as f64 {
        return Err(format!("too large: {s}"));
    }
    Ok(n.trunc().max(0.))
}

/// strconv.ParseFloat with its error text.
fn parse_float(s: &str) -> std::result::Result<f64, String> {
    go_float(s).ok_or_else(|| {
        let range = s.parse::<f64>().is_ok_and(f64::is_infinite) || s.contains(['x', 'X']);
        let why = if range && hex_or_decimal(s) {
            "value out of range"
        } else {
            "invalid syntax"
        };
        format!(
            "strconv.ParseFloat: parsing {}: {why}",
            super::super::params::quote(s.as_bytes())
        )
    })
}

// Whether s is a well-formed number whose value only overflows.
fn hex_or_decimal(s: &str) -> bool {
    s.parse::<f64>().is_ok() || {
        let rest = s.trim_start_matches(['+', '-']);
        let rest = rest.strip_prefix("0x").or_else(|| rest.strip_prefix("0X"));
        rest.and_then(|r| r.split_once(['p', 'P']))
            .is_some_and(|(m, e)| {
                !m.is_empty()
                    && m.chars().all(|c| c.is_ascii_hexdigit() || c == '.')
                    && e.trim_start_matches(['+', '-'])
                        .bytes()
                        .all(|b| b.is_ascii_digit())
            })
    }
}

/// Prometheus' model.ParseDuration, in nanoseconds, with its error text.
fn model_duration(s: &str) -> std::result::Result<i64, String> {
    match s {
        "0" => return Ok(0),
        "" => return Err("empty duration string".into()),
        _ => {}
    }
    let invalid = || {
        format!(
            "not a valid duration string: {}",
            super::super::params::quote(s.as_bytes())
        )
    };
    let (mut rest, mut total, mut last) = (s, 0u64, 0);
    while !rest.is_empty() {
        let digits = rest.len() - rest.trim_start_matches(|c: char| c.is_ascii_digit()).len();
        if digits == 0 {
            return Err(invalid());
        }
        let v: u64 = rest[..digits].parse().map_err(|_| invalid())?;
        rest = &rest[digits..];
        let end = rest
            .find(|c: char| c.is_ascii_digit())
            .unwrap_or(rest.len());
        if end == 0 {
            return Err(invalid());
        }
        let unit = &rest[..end];
        rest = &rest[end..];
        let (pos, mult) = match unit {
            "ms" => (7, 1_000_000u64),
            "s" => (6, 1_000_000_000),
            "m" => (5, 60_000_000_000),
            "h" => (4, 3_600_000_000_000),
            "d" => (3, 86_400_000_000_000),
            "w" => (2, 604_800_000_000_000),
            "y" => (1, 31_536_000_000_000_000),
            _ => {
                return Err(format!(
                    "unknown unit {} in duration {}",
                    super::super::params::quote(unit.as_bytes()),
                    super::super::params::quote(s.as_bytes())
                ));
            }
        };
        if pos <= last {
            return Err(invalid());
        }
        last = pos;
        if v > (1u64 << 63) / mult {
            return Err("duration out of range".into());
        }
        total += v * mult;
        if total > i64::MAX as u64 {
            return Err("duration out of range".into());
        }
    }
    Ok(total as i64)
}

/// Go's `strconv.ParseFloat`, which reads NaN only unsigned and refuses a number past the f64 range.
pub(super) fn go_float(s: &str) -> Option<f64> {
    let f = match s.parse::<f64>() {
        Ok(f) => f,
        Err(_) => hex_float(s)?,
    };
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

// Go's hexadecimal floats: 0x1.8p3, whose p exponent is required.
fn hex_float(s: &str) -> Option<f64> {
    let (sign, rest) = match s.as_bytes().first() {
        Some(b'-') => (-1., &s[1..]),
        Some(b'+') => (1., &s[1..]),
        _ => (1., s),
    };
    let rest = rest
        .strip_prefix("0x")
        .or_else(|| rest.strip_prefix("0X"))?;
    let (mantissa, exponent) = rest.split_once(['p', 'P'])?;
    let exponent: i32 = exponent.parse().ok()?;
    let (whole, fraction) = mantissa.split_once('.').unwrap_or((mantissa, ""));
    if whole.is_empty() && fraction.is_empty() {
        return None;
    }
    let mut value = 0f64;
    for c in whole.chars() {
        value = value * 16. + c.to_digit(16)? as f64;
    }
    let mut scale = 1. / 16.;
    for c in fraction.chars() {
        value += c.to_digit(16)? as f64 * scale;
        scale /= 16.;
    }
    let value = sign * value * 2f64.powi(exponent);
    value.is_finite().then_some(value)
}

#[derive(Clone, Copy)]
pub(super) enum Kind {
    Number,
    Bytes,
    Duration,
}
impl Kind {
    fn number(self, raw: &str) -> Option<f64> {
        self.convert(raw).ok()
    }
    /// Go's convertValue, with the error text of the parser that refused the value.
    fn convert(self, raw: &str) -> std::result::Result<f64, String> {
        let s = raw.trim();
        match self {
            Self::Number => parse_float(s),
            Self::Bytes => go_bytes(s),
            // Go's parseDuration: time.ParseDuration, then Prometheus' units such as 1d or 1w.
            Self::Duration => match super::super::trace::go_time_duration(s) {
                Some(ns) => Ok(ns as f64 / 1e9),
                None => model_duration(s).map(|ns| ns as f64 / 1e9),
            },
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
                Some(v) => match kind.convert(v) {
                    Ok(n) => l.value = n,
                    Err(detail) => l.set_err("SampleExtractionErr", &detail),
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
                let n = match kind.convert(raw) {
                    Ok(n) => n,
                    Err(detail) => {
                        l.set_err("LabelFilterErr", &detail);
                        return true;
                    }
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
