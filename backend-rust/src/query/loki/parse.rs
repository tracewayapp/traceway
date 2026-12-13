use super::*;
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

pub fn json(rows: &mut [Line], raw: &str, unpack: bool) -> Result<()> {
    let queries = fields(raw)?
        .into_iter()
        .map(|(k, s)| Ok((k, path(&s)?)))
        .collect::<Result<Vec<_>>>()?;
    for line in rows {
        let Ok(value @ Value::Object(_)) = serde_json::from_str::<Value>(&line.body) else {
            line.labels
                .insert("__error__".into(), "JSONParserErr".into());
            let first = line.body.trim_start().chars().next();
            let detail = match first {
                None => Some("unexpected end of JSON input".to_string()),
                Some('{' | '[' | '"' | 't' | 'f' | 'n' | '-' | '0'..='9') => None,
                Some(c) => Some(format!(
                    "invalid character {c:?} looking for beginning of value"
                )),
            };
            if let Some(message) = detail {
                line.labels.insert("__error_details__".into(), message);
            }
            continue;
        };
        if !queries.is_empty() {
            for (name, path) in &queries {
                let Some(v) = path.iter().try_fold(&value, |v, p| match p {
                    Part::Key(k) => v.get(k),
                    Part::Index(i) => v.get(*i),
                }) else {
                    continue;
                };
                if !v.is_null() {
                    extract(
                        &mut line.labels,
                        name,
                        v.as_str().map_or_else(|| v.to_string(), String::from),
                    )
                }
            }
            continue;
        }
        let Value::Object(obj) = value else {
            unreachable!()
        };
        let mut fields: Vec<_> = obj.into_iter().collect();
        while let Some((key, v)) = fields.pop() {
            match v {
                Value::String(s) if unpack && key == "_entry" => line.body = s,
                Value::String(s) => extract(&mut line.labels, &key, s),
                _ if unpack => {}
                Value::Object(obj) => {
                    fields.extend(obj.into_iter().map(|(k, v)| (format!("{key}_{k}"), v)))
                }
                Value::Null | Value::Array(_) => {}
                other => extract(&mut line.labels, &key, other.to_string()),
            }
        }
    }
    Ok(())
}

pub fn logfmt(rows: &mut [Line], mut raw: &str) -> Result<()> {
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
    let params = fields(raw)?;
    static TOKEN: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r#"^([^\s="]+)(?:=("(?:\\.|[^"\\])*"|[^\s"]*))?(?:\s+|$)"#).unwrap()
    });
    for line in rows {
        let mut rest = line.body.trim();
        let mut found = vec![];
        while !rest.is_empty() {
            let Some(cap) = TOKEN.captures(rest) else {
                if strict {
                    line.labels
                        .insert("__error__".into(), "LogfmtParserErr".into());
                    found.clear();
                    break;
                }
                rest = rest
                    .split_once(char::is_whitespace)
                    .map_or("", |(_, s)| s.trim_start());
                continue;
            };
            let raw = cap.get(2).map_or("", |m| m.as_str());
            let v = if raw.starts_with('"') {
                serde_json::from_str(raw).unwrap_or_default()
            } else {
                raw.to_owned()
            };
            if params.is_empty() {
                if keep || !v.is_empty() {
                    found.push((cap[1].to_owned(), v))
                }
            } else {
                for (name, key) in &params {
                    if key == &cap[1] {
                        found.push((name.to_string(), v.clone()))
                    }
                }
            }
            rest = &rest[cap[0].len()..];
        }
        for (k, v) in found {
            extract(&mut line.labels, &k, v)
        }
    }
    Ok(())
}

#[derive(Clone, Copy)]
enum Kind {
    Number,
    Bytes,
    Duration,
}
impl Kind {
    fn number(self, raw: &str) -> Option<f64> {
        let s = raw.trim();
        match self {
            Self::Number => s.parse().ok(),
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
pub fn unwrap(rows: &mut [Line], label: &str) -> Result<()> {
    let (kind, key) = if let Some((op, arg)) = label.split_once('(') {
        (
            match op.trim() {
                "duration" | "duration_seconds" => Kind::Duration,
                "bytes" => Kind::Bytes,
                _ => return Err(invalid()),
            },
            arg.strip_suffix(')').ok_or_else(invalid)?.trim(),
        )
    } else {
        (Kind::Number, label)
    };
    if key.is_empty() || escaped(key) != key {
        return Err(invalid());
    }
    for l in rows {
        if let Some(n) = l.labels.remove(key).and_then(|v| kind.number(&v)) {
            l.value = n
        } else {
            l.labels
                .insert("__error__".into(), "SampleExtractionErr".into());
        }
    }
    Ok(())
}
enum Condition {
    Number(String, String, Kind, f64),
    Text(String, VectorSelector),
    Pair(Box<Condition>, Box<Condition>, bool),
}
impl Condition {
    fn parse(s: &str, depth: usize) -> Result<Self> {
        if depth > 64 {
            return Err(invalid());
        }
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
                                Box::new(Self::parse(s[..i].trim(), depth + 1)?),
                                Box::new(Self::parse(rest.trim(), depth + 1)?),
                                sep != " or ",
                            ));
                        }
                    }
                }
                _ => {}
            }
        }
        if let Some(inner) = s.strip_prefix('(').and_then(|v| v.strip_suffix(')')) {
            return Self::parse(inner.trim(), depth + 1);
        }
        static TERM: LazyLock<Regex> = LazyLock::new(|| {
            Regex::new(r"^([a-zA-Z_][a-zA-Z_0-9]*)\s*(>=|<=|==|=~|!~|!=|>|<|=)\s*(.+)$").unwrap()
        });
        let cap = TERM.captures(s).ok_or_else(invalid)?;
        if cap[3].starts_with(['"', '`']) {
            let text = stages::literal(&cap[3])?;
            let matcher = selector(&format!(
                "log_line{{{}{}{}}}",
                &cap[1],
                &cap[2],
                json!(text)
            ))?;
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
                    l.labels.insert("__error__".into(), "LabelFilterErr".into());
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
pub fn filter(rows: &mut Vec<Line>, s: &str) -> Result<()> {
    let condition = Condition::parse(s, 0)?;
    rows.retain_mut(|l| condition.matches(l));
    Ok(())
}
