use super::*;
use base64::{Engine, engine::general_purpose::STANDARD};
use chrono::{NaiveDate, NaiveDateTime, TimeZone};
use std::sync::LazyLock;

const LIMIT: usize = 64 << 10;
fn append(out: &mut String, s: &str) -> Result<()> {
    if out.len() + s.len() > LIMIT {
        return Err(validation("the template renders more than 65536 bytes"));
    }
    out.push_str(s);
    Ok(())
}

enum Part {
    Text(String),
    Expr(ExprList),
    If(ExprList),
    Else,
    End,
}
enum Arg {
    Label(String),
    Text(String),
    Call(ExprList),
}
struct ExprList(Vec<(String, Vec<Arg>)>);
pub(super) struct Template(Vec<Part>);

fn parse(tokens: &[&str], i: &mut usize) -> Result<ExprList> {
    let mut pipe = vec![];
    loop {
        let mut op = String::new();
        let mut args = vec![];
        while *i < tokens.len() && !matches!(tokens[*i], "|" | ")") {
            let t = tokens[*i];
            *i += 1;
            if t == "(" {
                let inner = parse(tokens, i)?;
                if tokens.get(*i) != Some(&")") {
                    return Err(invalid());
                }
                *i += 1;
                args.push(Arg::Call(inner))
            } else if let Some(key) = t.strip_prefix('.') {
                args.push(Arg::Label(key.into()))
            } else if t.starts_with(['"', '`']) {
                args.push(Arg::Text(stages::literal(t)?))
            } else if t.parse::<f64>().is_ok() || matches!(t, "true" | "false") {
                args.push(Arg::Text(t.into()))
            } else if op.is_empty() && args.is_empty() {
                op = t.into()
            } else if matches!(t, "__line__" | "__timestamp__" | "now") {
                args.push(Arg::Call(ExprList(vec![(t.into(), vec![])])))
            } else {
                return Err(invalid());
            }
        }
        if op.is_empty() && (args.len() != 1 || !pipe.is_empty()) {
            return Err(invalid());
        }
        pipe.push((op, args));
        if tokens.get(*i) != Some(&"|") {
            break;
        }
        *i += 1;
    }
    Ok(ExprList(pipe))
}
impl ExprList {
    fn new(raw: &str) -> Result<Self> {
        static TOKENS: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r#""(?:[^"\\]|\\.)*"|`[^`]*`|[()|]|[^\s()|"]+"#).unwrap());
        let tokens = TOKENS
            .find_iter(raw)
            .map(|m| m.as_str())
            .collect::<Vec<_>>();
        let mut i = 0;
        let result = parse(&tokens, &mut i)?;
        if i != tokens.len() {
            return Err(invalid());
        }
        Ok(result)
    }
    fn eval(&self, line: &Line) -> Result<String> {
        let mut pipe = None;
        for (op, args) in &self.0 {
            let mut values = Vec::new();
            let mut available = LIMIT;
            for a in args {
                let v = match a {
                    Arg::Label(k) => line.labels.get(k).cloned().unwrap_or_default(),
                    Arg::Text(v) => v.clone(),
                    Arg::Call(call) => call.eval(line)?,
                };
                available = available
                    .checked_sub(v.len())
                    .ok_or(validation("the template renders more than 65536 bytes"))?;
                values.push(v);
            }
            values.extend(pipe.take());
            let v = call(line, op, &values)?;
            if v.len() > LIMIT {
                return Err(validation("the template renders more than 65536 bytes"));
            }
            pipe = Some(v)
        }
        pipe.ok_or_else(invalid)
    }
}
impl Template {
    pub fn new(mut text: &str) -> Result<Self> {
        let mut parts = vec![];
        let mut depth = 0;
        while let Some((prefix, other)) = text.split_once("{{") {
            let (expr, tail) = other.split_once("}}").ok_or_else(invalid)?;
            parts.push(Part::Text(
                if expr.starts_with("- ") {
                    prefix.trim_end()
                } else {
                    prefix
                }
                .into(),
            ));
            text = if expr.ends_with(" -") {
                tail.trim_start()
            } else {
                tail
            };
            let expr = expr.trim_start_matches("- ").trim_end_matches(" -").trim();
            parts.push(if let Some(cond) = expr.strip_prefix("if ") {
                depth += 1;
                Part::If(ExprList::new(cond)?)
            } else if expr == "else" && depth > 0 {
                Part::Else
            } else if expr == "end" && depth > 0 {
                depth -= 1;
                Part::End
            } else {
                Part::Expr(ExprList::new(expr)?)
            });
        }
        if depth != 0 {
            return Err(invalid());
        }
        parts.push(Part::Text(text.into()));
        Ok(Self(parts))
    }
    pub fn output(&self, line: &mut Line) -> Result<String> {
        Ok(self.try_output(line)?.unwrap_or_else(|| line.body.clone()))
    }
    pub fn try_output(&self, line: &mut Line) -> Result<Option<String>> {
        match self.render(line) {
            Err(e) if e.status() == 422 || e.message() == invalid().message() => {
                line.set_err("TemplateFormatErr", &e.message());
                Ok(None)
            }
            result => result.map(Some),
        }
    }
    fn render(&self, line: &Line) -> Result<String> {
        let mut stack = vec![];
        let mut active = true;
        let mut out = String::new();
        for part in &self.0 {
            match part {
                Part::Text(text) if active => append(&mut out, text)?,
                Part::Expr(expr) if active => append(&mut out, &expr.eval(line)?)?,
                Part::If(cond) => {
                    stack.push(active);
                    active = active && !matches!(cond.eval(line)?.as_str(), "" | "0" | "false")
                }
                Part::Else => active = stack.last().copied().unwrap_or_default() && !active,
                Part::End => active = stack.pop().ok_or_else(invalid)?,
                _ => {}
            }
        }
        Ok(out)
    }
}

fn layout(go: &str) -> String {
    static FORMAT: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"January|Monday|2006|Z07:00|-07:00|-0700|Jan|Mon|01|02|03|04|05|06|15|PM|MST|%")
            .unwrap()
    });
    FORMAT
        .replace_all(go, |c: &regex::Captures| match &c[0] {
            "2006" => "%Y",
            "06" => "%y",
            "01" => "%m",
            "02" => "%d",
            "03" => "%I",
            "04" => "%M",
            "05" => "%S",
            "15" => "%H",
            "PM" => "%p",
            "Jan" => "%b",
            "January" => "%B",
            "Mon" => "%a",
            "Monday" => "%A",
            "MST" => "%Z",
            "Z07:00" | "-07:00" => "%:z",
            "-0700" => "%z",
            _ => "%%",
        })
        .into_owned()
}

fn integer(s: &str) -> i64 {
    s.trim().parse().unwrap_or_else(|_| float(s) as i64)
}
fn float(s: &str) -> f64 {
    s.trim().parse().unwrap_or_default()
}
fn printf(fmt: &str, values: &[String]) -> Result<String> {
    static SPEC: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"%([-+ 0#]*)(\d*)(?:\.(\d+))?([%svqdfxXeg])").unwrap());
    let mut out = String::new();
    let mut end = 0;
    let mut args = values.iter();
    for c in SPEC.captures_iter(fmt) {
        let hit = c.get(0).unwrap();
        append(&mut out, &fmt[end..hit.start()])?;
        end = hit.end();
        if &c[4] == "%" {
            append(&mut out, "%")?;
            continue;
        }
        let width = if c[2].is_empty() {
            0
        } else {
            c[2].parse::<usize>().map_err(|_| invalid())?
        };
        let precision = c
            .get(3)
            .map_or(6, |v| v.as_str().parse::<usize>().unwrap_or(1001));
        if width > 1000 || precision > 1000 {
            return Err(validation(&format!(
                "printf width or precision {} is over 1000",
                width.max(precision)
            )));
        }
        let v = args.next().ok_or_else(invalid)?;
        let text = match &c[4] {
            "q" => format!("{v:?}"),
            "x" => format!("{:x}", integer(v)),
            "X" => format!("{:X}", integer(v)),
            "d" => integer(v).to_string(),
            "f" => format!("{:.*}", precision, float(v)),
            "e" => format!("{:.*e}", precision, float(v)),
            _ if c.get(3).is_some() => v.chars().take(precision).collect(),
            _ => v.clone(),
        };
        let padding = if c[1].contains('0') { "0" } else { " " }
            .repeat(width.saturating_sub(text.chars().count()));
        if !c[1].contains('-') {
            append(&mut out, &padding)?
        }
        append(&mut out, &text)?;
        if c[1].contains('-') {
            append(&mut out, &padding)?
        }
    }
    append(&mut out, &fmt[end..])?;
    Ok(out)
}
fn regex(s: &str) -> Result<Regex> {
    go_regex::compile(s).map_err(|e| validation(&e))
}
fn call(line: &Line, op: &str, values: &[String]) -> Result<String> {
    let get = |i: usize| values.get(i).map(String::as_str).unwrap_or_default();
    let (a, b, c) = (get(0), get(1), get(2));
    let (i, j) = (integer(a), integer(b));
    let (x, y) = (float(a), float(b));
    let mut out = String::new();
    Ok(match op {
        "" => a.into(),
        "__line__" => line.body.clone(),
        "__timestamp__" => DateTime::from_timestamp_nanos(line.at).to_rfc3339(),
        "now" => Utc::now().to_rfc3339(),
        "ToUpper" | "upper" => a.to_uppercase(),
        "ToLower" | "lower" => a.to_lowercase(),
        "TrimSpace" | "trim" => a.trim().to_owned(),
        "Trim" => a.trim_matches(|ch: char| b.contains(ch)).into(),
        "TrimLeft" => a.trim_start_matches(|ch: char| b.contains(ch)).into(),
        "TrimRight" => a.trim_end_matches(|ch: char| b.contains(ch)).into(),
        "TrimPrefix" => a.strip_prefix(b).unwrap_or(a).into(),
        "TrimSuffix" => a.strip_suffix(b).unwrap_or(a).into(),
        "trimAll" => b.trim_matches(|ch: char| a.contains(ch)).into(),
        "trimPrefix" => b.strip_prefix(a).unwrap_or(b).into(),
        "trimSuffix" => b.strip_suffix(a).unwrap_or(b).into(),
        "len" => a.len().to_string(),
        "title" => {
            let mut first = true;
            for ch in a.chars() {
                if first {
                    out.extend(ch.to_uppercase())
                } else {
                    out.push(ch)
                }
                first = ch.is_whitespace();
            }
            out
        }
        "contains" => b.contains(a).to_string(),
        "hasPrefix" => b.starts_with(a).to_string(),
        "hasSuffix" => b.ends_with(a).to_string(),
        "eq" => values.iter().skip(1).any(|s| s == a).to_string(),
        "ne" => (a != b).to_string(),
        "lt" => (a < b).to_string(),
        "le" => (a <= b).to_string(),
        "gt" => (a > b).to_string(),
        "ge" => (a >= b).to_string(),
        "not" => matches!(a, "" | "false" | "0").to_string(),
        "default" => if b.is_empty() { a } else { b }.into(),
        "trunc" if i >= 0 => b.chars().take(i as usize).collect(),
        "trunc" => {
            let n = i.unsigned_abs() as usize;
            let start = b.char_indices().rev().nth(n - 1).map_or(0, |v| v.0);
            b[start..].into()
        }
        "substr" if i < 0 => c.chars().take(j.max(0) as usize).collect(),
        "substr" if j >= 0 && i >= j => String::new(),
        "substr" => {
            let rest = c.chars().skip(i as usize);
            if j < 0 {
                rest.collect()
            } else {
                rest.take((j - i) as usize).collect()
            }
        }
        "alignLeft" | "alignRight" => {
            let n = i.clamp(0, 1000) as usize;
            let w = b.chars().count();
            let pad = " ".repeat(n.saturating_sub(w));
            if op == "alignLeft" {
                b.chars().take(n).collect::<String>() + &pad
            } else {
                pad + &b.chars().skip(w.saturating_sub(n)).collect::<String>()
            }
        }
        "indent" | "nindent" => {
            let pad = " ".repeat(i.clamp(0, 100) as usize);
            if op == "nindent" {
                out.push('\n')
            }
            for (idx, text) in b.split('\n').enumerate() {
                if idx != 0 {
                    out.push('\n')
                }
                append(&mut out, &pad)?;
                append(&mut out, text)?;
            }
            out
        }
        "repeat" => {
            let n = i.clamp(0, 1000) as usize;
            if b.len() * n > LIMIT {
                return Err(validation("the template renders more than 65536 bytes"));
            }
            b.repeat(n)
        }
        "Replace" | "replace" => {
            let (s, needle, repl, n) = if op == "Replace" {
                (a, b, c, integer(get(3)))
            } else {
                (c, a, b, -1)
            };
            let mut last = 0;
            for (pos, _) in
                s.match_indices(needle)
                    .take(if n < 0 { usize::MAX } else { n as usize })
            {
                append(&mut out, &s[last..pos])?;
                append(&mut out, repl)?;
                last = pos + needle.len()
            }
            append(&mut out, &s[last..])?;
            out
        }
        "count" => regex(a)?.find_iter(b).count().to_string(),
        "regexReplaceAll" | "regexReplaceAllLiteral" => {
            let re = regex(a)?;
            let mut last = 0;
            for cap in re.captures_iter(b) {
                let hit = cap.get(0).unwrap();
                append(&mut out, &b[last..hit.start()])?;
                if op == "regexReplaceAll" {
                    if c.matches('$').count().saturating_mul(b.len()) > LIMIT * 2 {
                        return Err(invalid());
                    }
                    cap.expand(c, &mut out)
                } else {
                    append(&mut out, c)?
                }
                last = hit.end()
            }
            append(&mut out, &b[last..])?;
            out
        }
        "printf" => printf(a, values.get(1..).unwrap_or_default())?,
        "urlencode" => url::form_urlencoded::byte_serialize(a.as_bytes())
            .collect::<String>()
            .replace('*', "%2A")
            .replace("%7E", "~"),
        "urldecode" => {
            url::form_urlencoded::parse(format!("x={}", a.replace('&', "%26")).as_bytes())
                .next()
                .ok_or_else(invalid)?
                .1
                .into_owned()
        }
        "b64enc" => STANDARD.encode(a),
        "b64dec" => match STANDARD.decode(a) {
            Ok(v) => String::from_utf8_lossy(&v).into_owned(),
            Err(e) => {
                let at = match e {
                    base64::DecodeError::InvalidByte(at, _) => at,
                    _ => a.len() / 4 * 4,
                };
                format!("illegal base64 data at input byte {at}")
            }
        },
        "int" => i.to_string(),
        "float64" => number(x),
        "add" => i.wrapping_add(j).to_string(),
        "sub" => i.wrapping_sub(j).to_string(),
        "mul" => i.wrapping_mul(j).to_string(),
        "div" | "mod" if j == 0 => "0".into(),
        "div" => i.wrapping_div(j).to_string(),
        "mod" => i.wrapping_rem(j).to_string(),
        "max" => i.max(j).to_string(),
        "min" => i.min(j).to_string(),
        "maxf" => number(x.max(y)),
        "minf" => number(x.min(y)),
        "addf" => number(x + y),
        "subf" => number(x - y),
        "mulf" => number(x * y),
        "divf" => number(x / y),
        "ceil" => number(x.ceil()),
        "floor" => number(x.floor()),
        "round" => number(x.round()),
        "unixEpoch" => date(a)?.timestamp().to_string(),
        "unixEpochMillis" => date(a)?.timestamp_millis().to_string(),
        "unixEpochNanos" => date(a)?
            .timestamp_nanos_opt()
            .ok_or_else(invalid)?
            .to_string(),
        "date" => date(b)?.format(&layout(a)).to_string(),
        "toDate" | "toDateInZone" => {
            let (zone, text) = if op == "toDateInZone" {
                (b, c)
            } else {
                ("UTC", b)
            };
            let zone = zone.parse::<chrono_tz::Tz>().unwrap_or(chrono_tz::UTC);
            let format = layout(a);
            let naive = NaiveDateTime::parse_from_str(text, &format)
                .ok()
                .or_else(|| {
                    NaiveDate::parse_from_str(text, &format)
                        .ok()?
                        .and_hms_opt(0, 0, 0)
                });
            naive
                .and_then(|t| zone.from_local_datetime(&t).earliest())
                .map(|t| t.to_rfc3339())
                .unwrap_or("0001-01-01T00:00:00Z".into())
        }
        "unixToTime" if a.parse::<i64>().is_err() => {
            return Err(validation(&format!("unixToTime: {a:?} is not a number")));
        }
        "unixToTime" => match a.len() {
            10 => DateTime::from_timestamp(i, 0),
            13 => DateTime::from_timestamp_millis(i),
            16 => DateTime::from_timestamp_micros(i),
            19 => Some(DateTime::from_timestamp_nanos(i)),
            _ => None,
        }
        .ok_or_else(|| validation(&format!("unixToTime: {a:?} is not a timestamp in seconds, milliseconds, microseconds or nanoseconds")))?
        .to_rfc3339(),
        _ => return Err(err(400, &format!("invalid template function {op}"))),
    })
}
