use super::*;
use serde::de::{Deserializer, MapAccess, SeqAccess, Visitor};
use serde_json::Map;

type Checked<T = Value> = std::result::Result<T, String>;
pub type Fields = &'static [(&'static str, Go)];
pub enum Go {
    Text,
    Flag,
    Int,
    Int32,
    Byte,
    Uint32,
    Float,
    Time,
    Dict,
    Texts,
    Rows(&'static str, Fields),
    Nested(&'static str, Fields),
    Page(&'static str, i64),
}
pub const PAGE: Go = Go::Page("PaginationParams", 100);
const PAGING: Fields = &[("page", Go::Int), ("pageSize", Go::Int)];

enum Doc {
    Null,
    Flag(bool),
    Number(String),
    Text(String),
    List(Vec<Doc>),
    Object(Vec<(String, Doc)>),
}
impl<'de> Deserialize<'de> for Doc {
    fn deserialize<D: Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        struct Read;
        impl<'de> Visitor<'de> for Read {
            type Value = Doc;
            fn expecting(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
                f.write_str("JSON")
            }
            fn visit_unit<E>(self) -> std::result::Result<Doc, E> {
                Ok(Doc::Null)
            }
            fn visit_bool<E>(self, v: bool) -> std::result::Result<Doc, E> {
                Ok(Doc::Flag(v))
            }
            fn visit_u64<E>(self, v: u64) -> std::result::Result<Doc, E> {
                Ok(Doc::Number(v.to_string()))
            }
            fn visit_i64<E>(self, v: i64) -> std::result::Result<Doc, E> {
                Ok(Doc::Number(v.to_string()))
            }
            fn visit_f64<E>(self, v: f64) -> std::result::Result<Doc, E> {
                Ok(Doc::Number(json!(v).to_string()))
            }
            fn visit_str<E>(self, v: &str) -> std::result::Result<Doc, E> {
                Ok(Doc::Text(v.into()))
            }
            fn visit_seq<A: SeqAccess<'de>>(self, mut a: A) -> std::result::Result<Doc, A::Error> {
                let mut items = vec![];
                while let Some(v) = a.next_element()? {
                    items.push(v)
                }
                Ok(Doc::List(items))
            }
            fn visit_map<A: MapAccess<'de>>(self, mut a: A) -> std::result::Result<Doc, A::Error> {
                let mut items = vec![];
                while let Some(e) = a.next_entry()? {
                    items.push(e)
                }
                Ok(Doc::Object(items))
            }
        }
        d.deserialize_any(Read)
    }
}
impl Doc {
    fn kind(&self, literal: bool) -> String {
        match self {
            Doc::Number(n) if literal => format!("number {n}"),
            Doc::Number(_) => "number".into(),
            Doc::Flag(_) => "bool".into(),
            Doc::Text(_) => "string".into(),
            Doc::List(_) => "array".into(),
            _ => "object".into(),
        }
    }
}
impl Go {
    fn name(&self) -> String {
        match self {
            Go::Text => "string".into(),
            Go::Flag => "bool".into(),
            Go::Int => "int".into(),
            Go::Int32 => "int32".into(),
            Go::Byte => "uint8".into(),
            Go::Uint32 => "uint32".into(),
            Go::Float => "float64".into(),
            Go::Time => "time.Time".into(),
            Go::Dict => "map[string]string".into(),
            Go::Texts => "[]string".into(),
            Go::Rows(n, _) => format!("[]controllers.{n}"),
            Go::Nested(n, _) | Go::Page(n, _) => format!("controllers.{n}"),
        }
    }
    fn zero(&self) -> Value {
        match self {
            Go::Nested(..) => json!({}),
            _ => json!(""),
        }
    }
    fn fit(&self, v: &Doc, path: &str, field: bool, old: Option<Value>) -> Checked {
        let whole = matches!(self, Go::Int | Go::Int32 | Go::Byte | Go::Uint32);
        let unfit = || {
            let field = if field { "Go struct field " } else { "" };
            let (kind, name) = (v.kind(whole), self.name());
            format!("json: cannot unmarshal {kind} into {field}{path} of type {name}")
        };
        let each = |of: &Go, items: &[Doc]| {
            let fit = |(i, v): (usize, &Doc)| match v {
                Doc::Null => Ok(of.zero()),
                v => of.fit(v, &format!("{path}.{i}"), false, None),
            };
            items.iter().enumerate().map(fit).collect::<Checked<_>>()
        };
        Ok(match (self, v) {
            (Go::Text, Doc::Text(s)) => json!(s),
            (Go::Flag, Doc::Flag(b)) => json!(b),
            (Go::Float, Doc::Number(n)) => json!(n.parse::<f64>().map_err(|_| unfit())?),
            (Go::Int, Doc::Number(n)) => json!(n.parse::<i64>().map_err(|_| unfit())?),
            (Go::Int32, Doc::Number(n)) => json!(n.parse::<i32>().map_err(|_| unfit())?),
            (Go::Byte, Doc::Number(n)) => json!(n.parse::<u8>().map_err(|_| unfit())?),
            (Go::Uint32, Doc::Number(n)) => json!(n.parse::<u32>().map_err(|_| unfit())?),
            (Go::Time, Doc::Text(s)) => json!(time(s)?),
            (Go::Texts, Doc::List(items)) => each(&Go::Text, items)?,
            (Go::Rows(n, fields), Doc::List(items)) => each(&Go::Nested(n, fields), items)?,
            (Go::Dict, Doc::Object(items)) => {
                let mut out = Map::new();
                for (key, v) in items {
                    let text = match v {
                        Doc::Null => json!(""),
                        v => Go::Text.fit(v, &format!("{path}.{key}"), true, None)?,
                    };
                    out.insert(key.clone(), text);
                }
                Value::Object(out)
            }
            (Go::Nested(_, fields), Doc::Object(items)) => object(items, fields, path, old)?,
            (Go::Page(..), Doc::Object(items)) => object(items, PAGING, path, old)?,
            _ => return Err(unfit()),
        })
    }
}
fn object(items: &[(String, Doc)], fields: Fields, path: &str, old: Option<Value>) -> Checked {
    let mut out = match old {
        Some(Value::Object(old)) => old,
        _ => Map::new(),
    };
    for (key, v) in items {
        let exact = fields.iter().find(|f| f.0 == key);
        let Some((name, kind)) = exact.or_else(|| {
            fields
                .iter()
                .find(|f| f.0.eq_ignore_ascii_case(key))
        }) else {
            continue;
        };
        if matches!(v, Doc::Null) {
            if matches!(kind, Go::Dict | Go::Texts | Go::Rows(..)) {
                out.remove(*name);
            }
            continue;
        }
        let old = out.remove(*name);
        out.insert(
            name.to_string(),
            kind.fit(v, &format!("{path}.{key}"), true, old)?,
        );
    }
    Ok(Value::Object(out))
}
fn quote(s: &str) -> String {
    let mut out = String::from("\"");
    for c in s.chars() {
        if c >= '\u{80}' || c < ' ' {
            for b in c.encode_utf8(&mut [0; 4]).bytes() {
                out += &format!("\\x{b:02x}")
            }
        } else {
            if c == '"' || c == '\\' {
                out.push('\\')
            }
            out.push(c)
        }
    }
    out + "\""
}
pub fn time(s: &str) -> Checked<DateTime<Utc>> {
    let b = s.as_bytes();
    let bad = |at: usize, part: &str| {
        format!(
            "parsing time {} as \"2006-01-02T15:04:05Z07:00\": cannot parse {} as {}",
            quote(s),
            quote(&s[at..]),
            quote(part)
        )
    };
    let range = |what: &str| format!("parsing time {}: {what} out of range", quote(s));
    let digit = |i: usize| b.get(i).is_some_and(u8::is_ascii_digit);
    let number = |at: usize, fixed: bool, part: &str| {
        if !digit(at) || (fixed && !digit(at + 1)) {
            return Err(bad(at, part));
        }
        let first = (b[at] - b'0') as u32;
        Ok(if digit(at + 1) {
            (first * 10 + (b[at + 1] - b'0') as u32, at + 2)
        } else {
            (first, at + 1)
        })
    };
    let skip = |at: usize, c: u8| {
        if b.get(at) == Some(&c) {
            Ok(at + 1)
        } else {
            Err(bad(at, &(c as char).to_string()))
        }
    };
    if b.len() < 4 || !b[..4].iter().all(u8::is_ascii_digit) {
        return Err(bad(0, "2006"));
    }
    let year: i32 = s[..4].parse().unwrap_or_default();
    let (month, at) = number(skip(4, b'-')?, true, "01")?;
    if !(1..=12).contains(&month) {
        return Err(range("month"));
    }
    let (day, at) = number(skip(at, b'-')?, true, "02")?;
    let (hour, at) = number(skip(at, b'T')?, false, "15")?;
    if hour >= 24 {
        return Err(range("hour"));
    }
    let (minute, at) = number(skip(at, b':')?, true, "04")?;
    if minute >= 60 {
        return Err(range("minute"));
    }
    let (second, mut at) = number(skip(at, b':')?, true, "05")?;
    if second >= 60 {
        return Err(range("second"));
    }
    let mut nanos = 0;
    if matches!(b.get(at), Some(b'.' | b',')) && digit(at + 1) {
        let start = at + 1;
        at = start;
        while digit(at) {
            at += 1
        }
        nanos = format!("{:0<9}", &s[start..at.min(start + 9)])
            .parse()
            .unwrap_or_default();
    }
    let mut offset = 0;
    if b.get(at) == Some(&b'Z') {
        at += 1
    } else {
        if b.len() < at + 6 || b[at + 3] != b':' {
            return Err(bad(at, "Z07:00"));
        }
        let (hours, _) = number(at + 1, true, "").map_err(|_| bad(at, "Z07:00"))?;
        let (minutes, _) = number(at + 4, true, "").map_err(|_| bad(at, "Z07:00"))?;
        if hours > 24 {
            return Err(range("time zone offset hour"));
        }
        if minutes > 60 {
            return Err(range("time zone offset minute"));
        }
        offset = (hours * 60 + minutes) as i64 * 60;
        match b[at] {
            b'+' => {}
            b'-' => offset = -offset,
            _ => return Err(bad(at, "Z07:00")),
        }
        at += 6
    }
    if at < b.len() {
        return Err(format!(
            "parsing time {}: extra text: {}",
            quote(s),
            quote(&s[at..])
        ));
    }
    chrono::NaiveDate::from_ymd_opt(year, month, day)
        .and_then(|d| d.and_hms_nano_opt(hour, minute, second, nanos))
        .and_then(|t| t.checked_sub_signed(chrono::Duration::seconds(offset)))
        .map(|t| t.and_utc())
        .ok_or_else(|| range("day"))
}
pub fn bind(body: &[u8], name: &str, fields: Fields) -> Result {
    bind_as(body, name, name, &format!("controllers.{name}"), fields)
}
pub fn bind_as(body: &[u8], name: &str, path: &str, top: &str, fields: Fields) -> Result {
    if body.iter().all(u8::is_ascii_whitespace) {
        return Err(err(400, "EOF"));
    }
    let mut source = serde_json::Deserializer::from_slice(body);
    let doc = Doc::deserialize(&mut source).map_err(|e| {
        if e.is_eof() {
            err(400, "unexpected EOF")
        } else {
            invalid()
        }
    })?;
    let mut out = match &doc {
        Doc::Null => json!({}),
        Doc::Object(items) => object(items, fields, path, None).map_err(|e| err(400, &e))?,
        other => {
            return Err(err(
                400,
                &format!(
                    "json: cannot unmarshal {} into Go value of type {top}",
                    other.kind(false)
                ),
            ));
        }
    };
    for (key, kind) in fields {
        if matches!(kind, Go::Time) && out.get(key).is_none() {
            out[*key] = json!("0001-01-01T00:00:00Z")
        }
    }
    if let Some(max) = fields.iter().find_map(|f| match f.1 {
        Go::Page(_, max) => Some(max),
        _ => None,
    }) {
        let failed = |field: &str, tag: &str| {
            format!(
                "Key: '{name}.Pagination.{field}' Error:Field validation for '{field}' failed on the '{tag}' tag"
            )
        };
        let read = |key: &str| out["pagination"][key].as_i64().unwrap_or_default();
        let mut found = vec![];
        if read("page") < 1 {
            found.push(failed("Page", "min"))
        }
        match read("pageSize") {
            n if n < 1 => found.push(failed("PageSize", "min")),
            n if n > max => found.push(failed("PageSize", "max")),
            _ => {}
        }
        if !found.is_empty() {
            return Err(err(400, &found.join("\n")));
        }
    }
    Ok(out)
}
pub fn read<T: serde::de::DeserializeOwned>(body: &[u8], name: &str, fields: Fields) -> Result<T> {
    serde_json::from_value(bind(body, name, fields)?).map_err(|_| invalid())
}
pub fn zero(t: &DateTime<Utc>) -> bool {
    t.timestamp() == -62135596800 && t.timestamp_subsec_nanos() == 0
}
pub fn unescape(s: &str) -> String {
    let b = s.as_bytes();
    let (mut out, mut i) = (vec![], 0);
    while i < b.len() {
        if b[i] != b'%' {
            out.push(b[i]);
            i += 1;
            continue;
        }
        let hex = s.get(i + 1..i + 3).filter(|h| h.bytes().all(|c| c.is_ascii_hexdigit()));
        let Some(byte) = hex.and_then(|h| u8::from_str_radix(h, 16).ok()) else {
            return s.into();
        };
        out.push(byte);
        i += 3
    }
    String::from_utf8_lossy(&out).into_owned()
}
