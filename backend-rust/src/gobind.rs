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
    Duration,
    Time,
    Raw,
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
    /// The body's first value with every number as written, which serde only keeps as an f64.
    fn read(body: &[u8]) -> serde_json::Result<Doc> {
        let parse = |b: &[u8]| Doc::deserialize(&mut crate::go_json::reader(b)?);
        let mut doc = parse(body).or_else(|e| {
            let readable = readable(body);
            match finite(readable.as_deref().unwrap_or(body)).or(readable) {
                Some(b) => parse(&b),
                None => Err(e),
            }
        })?;
        let mut scan = Scan {
            b: body,
            i: 0,
            numbers: vec![],
            depth: 0,
        };
        if let Ok(first) = scan.token()
            && scan.value(first).is_ok()
        {
            let text = |(a, b): (usize, usize)| String::from_utf8_lossy(&body[a..b]).into_owned();
            doc.literal(&mut scan.numbers.into_iter().map(text));
        }
        Ok(doc)
    }
    fn literal(&mut self, next: &mut dyn Iterator<Item = String>) {
        match self {
            Doc::Number(n) => {
                if let Some(text) = next.next() {
                    *n = text
                }
            }
            Doc::List(items) => items.iter_mut().for_each(|v| v.literal(next)),
            Doc::Object(items) => items.iter_mut().for_each(|(_, v)| v.literal(next)),
            _ => {}
        }
    }
    fn encode(&self) -> String {
        match self {
            Doc::Null => "null".into(),
            Doc::Flag(b) => b.to_string(),
            Doc::Number(n) => n.clone(),
            Doc::Text(s) => json!(s).to_string(),
            Doc::List(items) => format!(
                "[{}]",
                items.iter().map(Doc::encode).collect::<Vec<_>>().join(",")
            ),
            Doc::Object(items) => format!(
                "{{{}}}",
                items
                    .iter()
                    .map(|(k, v)| format!("{}:{}", json!(k), v.encode()))
                    .collect::<Vec<_>>()
                    .join(",")
            ),
        }
    }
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
            Go::Duration => "time.Duration".into(),
            Go::Time => "time.Time".into(),
            Go::Raw => "json.RawMessage".into(),
            Go::Dict => "map[string]string".into(),
            Go::Texts => "[]string".into(),
            // A name with a package names a pointer element with a leading '*'.
            Go::Rows(n, _) if n.contains('.') => format!("[]{n}"),
            Go::Rows(n, _) => format!("[]controllers.{n}"),
            Go::Nested(n, _) if n.contains('.') => n.trim_start_matches('*').to_owned(),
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
        let whole = matches!(
            self,
            Go::Int | Go::Int32 | Go::Byte | Go::Uint32 | Go::Float | Go::Duration
        );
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
            (Go::Float, Doc::Number(n)) => {
                json!(
                    n.parse::<f64>()
                        .ok()
                        .filter(|f| f.is_finite())
                        .ok_or_else(unfit)?
                )
            }
            (Go::Int | Go::Duration, Doc::Number(n)) => {
                json!(n.parse::<i64>().map_err(|_| unfit())?)
            }
            (Go::Raw, v) => serde_json::from_str(&v.encode()).unwrap_or_default(),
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
        let Some((name, kind)) =
            exact.or_else(|| fields.iter().find(|f| f.0.eq_ignore_ascii_case(key)))
        else {
            continue;
        };
        if matches!(v, Doc::Null) {
            if matches!(kind, Go::Dict | Go::Texts | Go::Rows(..)) {
                out.shift_remove(*name);
            }
            continue;
        }
        let old = out.get(*name).cloned();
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
        if !(' '..'\u{80}').contains(&c) {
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
            quote(&String::from_utf8_lossy(&b[at..])),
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
/// The character at the start of `rest` as Go's JSON decoder names it: strconv.Quote of the rune
/// in single quotes, or of the byte when it does not start valid UTF-8.
fn quote_char(rest: &[u8]) -> String {
    let len = rest
        .first()
        .map_or(1, |&c| match c {
            0xc0..0xe0 => 2,
            0xe0..0xf0 => 3,
            0xf0.. => 4,
            _ => 1,
        })
        .min(rest.len());
    let inner = match std::str::from_utf8(&rest[..len])
        .ok()
        .and_then(|s| s.chars().next())
    {
        Some('\'') => return "'\\''".into(),
        Some('"') => return "'\"'".into(),
        Some(c) => go_escape(c),
        None => format!("\\x{:02x}", rest[0]),
    };
    format!("'{inner}'")
}
fn go_escape(c: char) -> String {
    match c {
        '\\' => "\\\\".into(),
        '\x07' => "\\a".into(),
        '\x08' => "\\b".into(),
        '\x0c' => "\\f".into(),
        '\n' => "\\n".into(),
        '\r' => "\\r".into(),
        '\t' => "\\t".into(),
        '\x0b' => "\\v".into(),
        c if (c as u32) < 0x20 || c == '\x7f' => format!("\\x{:02x}", c as u32),
        c if c.is_control() || matches!(c as u32, 0xa0 | 0xad) => {
            format!("\\u{:04x}", c as u32)
        }
        c => c.to_string(),
    }
}
/// Go's `%#q`: back quotes when the text allows them, else a double-quoted string.
fn quote_sequence(b: &[u8]) -> String {
    match std::str::from_utf8(b) {
        Ok(s)
            if !s
                .chars()
                .any(|c| c == '`' || c != '\t' && (c < ' ' || c == '\x7f')) =>
        {
            format!("`{s}`")
        }
        _ => {
            let mut out = String::from('"');
            for chunk in b.utf8_chunks() {
                for c in chunk.valid().chars() {
                    match c {
                        '"' => out.push_str("\\\""),
                        c => out += &go_escape(c),
                    }
                }
                for byte in chunk.invalid() {
                    out += &format!("\\x{byte:02x}")
                }
            }
            out + "\""
        }
    }
}
struct Scan<'a> {
    b: &'a [u8],
    i: usize,
    numbers: Vec<(usize, usize)>,
    depth: usize,
}
/// `Err(None)` is the end of the body inside a value.
type Scanned = std::result::Result<(), Option<String>>;
impl Scan<'_> {
    fn bad(&self, context: &str) -> Scanned {
        let rest = &self.b[self.i.saturating_sub(1)..];
        Err(Some(format!(
            "invalid character {} {context}",
            quote_char(rest)
        )))
    }
    fn next(&mut self) -> std::result::Result<u8, Option<String>> {
        let c = *self.b.get(self.i).ok_or(None)?;
        self.i += 1;
        Ok(c)
    }
    fn token(&mut self) -> std::result::Result<u8, Option<String>> {
        loop {
            match self.next()? {
                b' ' | b'\t' | b'\n' | b'\r' => {}
                c => return Ok(c),
            }
        }
    }
    fn peek(&self) -> Option<u8> {
        self.b.get(self.i).copied()
    }
    fn digits(&mut self) {
        while self.peek().is_some_and(|c| c.is_ascii_digit()) {
            self.i += 1
        }
    }
    fn value(&mut self, c: u8) -> Scanned {
        if matches!(c, b'{' | b'[') {
            if self.depth == 10000 {
                return self.bad("exceeded max depth");
            }
            self.depth += 1;
            let nested = self.nested(c);
            self.depth -= 1;
            return nested;
        }
        self.nested(c)
    }
    fn nested(&mut self, c: u8) -> Scanned {
        match c {
            b'{' => {
                let mut c = self.token()?;
                if c == b'}' {
                    return Ok(());
                }
                loop {
                    if c != b'"' {
                        return self.bad("looking for beginning of object key string");
                    }
                    self.string()?;
                    let colon = self.token()?;
                    if colon != b':' {
                        return self.bad("after object key");
                    }
                    let first = self.token()?;
                    self.value(first)?;
                    match self.token()? {
                        b',' => c = self.token()?,
                        b'}' => return Ok(()),
                        _ => return self.bad("after object key:value pair"),
                    }
                }
            }
            b'[' => {
                let mut c = self.token()?;
                if c == b']' {
                    return Ok(());
                }
                loop {
                    self.value(c)?;
                    match self.token()? {
                        b',' => c = self.token()?,
                        b']' => return Ok(()),
                        _ => return self.bad("after array element"),
                    }
                }
            }
            b'"' => self.string(),
            b'-' | b'0'..=b'9' => self.number(c),
            b't' => self.literal("true"),
            b'f' => self.literal("false"),
            b'n' => self.literal("null"),
            _ => self.bad("looking for beginning of value"),
        }
    }
    fn escape(&self, start: usize) -> Scanned {
        let end = if self.b.get(start + 1) == Some(&b'u') {
            start + 6
        } else {
            start + 2
        };
        let sequence = &self.b[start..end.min(self.b.len())];
        Err(Some(format!(
            "invalid escape sequence {} in string",
            quote_sequence(sequence)
        )))
    }
    fn string(&mut self) -> Scanned {
        loop {
            match self.next()? {
                b'"' => return Ok(()),
                b'\\' => {
                    let start = self.i - 1;
                    match self.next()? {
                        b'"' | b'\\' | b'/' | b'b' | b'f' | b'n' | b'r' | b't' => {}
                        b'u' => {
                            for _ in 0..4 {
                                if !self.next()?.is_ascii_hexdigit() {
                                    return self.escape(start);
                                }
                            }
                        }
                        _ => return self.escape(start),
                    }
                }
                c if c < 0x20 => return self.bad("in string"),
                _ => {}
            }
        }
    }
    fn number(&mut self, c: u8) -> Scanned {
        let start = self.i - 1;
        self.number_end(c)?;
        self.numbers.push((start, self.i));
        Ok(())
    }
    fn number_end(&mut self, c: u8) -> Scanned {
        let digit = |s: &mut Self| -> Scanned {
            if s.next()?.is_ascii_digit() {
                s.digits();
                Ok(())
            } else {
                s.bad("in numeric literal")
            }
        };
        if c == b'-' {
            if self.peek() == Some(b'0') {
                self.i += 1
            } else {
                digit(self)?
            }
        } else if c != b'0' {
            self.digits()
        }
        if self.peek() == Some(b'.') {
            self.i += 1;
            digit(self)?
        }
        if matches!(self.peek(), Some(b'e' | b'E')) {
            self.i += 1;
            if matches!(self.peek(), Some(b'+' | b'-')) {
                self.i += 1
            }
            digit(self)?
        }
        Ok(())
    }
    fn literal(&mut self, word: &str) -> Scanned {
        for expected in word.bytes().skip(1) {
            if self.next()? != expected {
                return self.bad(&format!(
                    "in literal {word} (expecting {})",
                    quote_char(&[expected])
                ));
            }
        }
        Ok(())
    }
}
/// What Go's `json.Decoder` says about a body whose first value does not decode: `EOF`,
/// `unexpected EOF`, or the scanner's syntax error. `None` when Go would read it.
pub fn syntax(body: &[u8]) -> Option<String> {
    if body.iter().all(u8::is_ascii_whitespace) {
        return Some("EOF".into());
    }
    let mut scan = Scan {
        b: body,
        i: 0,
        numbers: vec![],
        depth: 0,
    };
    let first = scan.token().ok()?;
    match scan.value(first) {
        Ok(()) => None,
        Err(None) => Some("unexpected EOF".into()),
        Err(message) => message,
    }
}
/// A body Go reads although serde does not, rewritten the way Go reads it: invalid UTF-8 and
/// unpaired surrogate escapes become U+FFFD. `None` when Go refuses it too.
pub fn readable(body: &[u8]) -> Option<Vec<u8>> {
    if syntax(body).is_some() {
        return None;
    }
    let text = String::from_utf8_lossy(body);
    let b = text.as_bytes();
    let hex = |at: usize| {
        b.get(at..at + 6)
            .filter(|e| e.starts_with(b"\\u"))
            .and_then(|e| std::str::from_utf8(&e[2..]).ok())
            .and_then(|h| u16::from_str_radix(h, 16).ok())
    };
    let (mut out, mut i, mut quoted) = (Vec::with_capacity(b.len()), 0, false);
    while i < b.len() {
        match b[i] {
            b'"' => quoted = !quoted,
            b'\\' if quoted => {
                let high = hex(i).filter(|u| (0xd800..0xdc00).contains(u));
                let paired =
                    high.is_some() && hex(i + 6).is_some_and(|u| (0xdc00..0xe000).contains(&u));
                if paired {
                    out.extend_from_slice(&b[i..i + 12]);
                    i += 12;
                } else if hex(i).is_some_and(|u| (0xd800..0xe000).contains(&u)) {
                    out.extend_from_slice(b"\\ufffd");
                    i += 6;
                } else {
                    out.extend_from_slice(&b[i..(i + 2).min(b.len())]);
                    i += 2;
                }
                continue;
            }
            _ => {}
        }
        out.push(b[i]);
        i += 1
    }
    Some(out)
}
thread_local! {
    static CUT: std::cell::RefCell<Option<(String, bool)>> = const { std::cell::RefCell::new(None) };
}
/// Runs a handler whose request body ended in `cut`, the error Go's body reader returned, and
/// says whether the handler read as far as that error.
pub fn with_cut<R>(cut: Option<String>, f: impl FnOnce() -> R) -> (R, bool) {
    struct Clear;
    impl Drop for Clear {
        fn drop(&mut self) {
            CUT.with(|c| c.borrow_mut().take());
        }
    }
    CUT.with(|c| *c.borrow_mut() = cut.map(|s| (s, false)));
    let clear = Clear;
    let out = f();
    let reached = CUT.with(|c| c.borrow().as_ref().is_some_and(|c| c.1));
    drop(clear);
    (out, reached)
}
/// The error the body ended in, for a handler that reads that far.
pub fn cut() -> Option<String> {
    CUT.with(|c| {
        c.borrow_mut().as_mut().map(|c| {
            c.1 = true;
            c.0.clone()
        })
    })
}
pub fn bind(body: &[u8], name: &str, fields: Fields) -> Result {
    bind_as(body, name, name, &format!("controllers.{name}"), fields)
}
fn decode(doc: &Doc, path: &str, top: &str, fields: Fields) -> Checked {
    match doc {
        Doc::Null => Ok(json!({})),
        Doc::Object(items) => object(items, fields, path, None),
        other => Err(format!(
            "json: cannot unmarshal {} into Go value of type {top}",
            other.kind(false)
        )),
    }
}
/// The body with every number past the f64 range written as 0.5. serde refuses such a number;
/// Go reads it and refuses it only in a typed field, as integer and string fields refuse 0.5.
pub fn finite(body: &[u8]) -> Option<Vec<u8>> {
    let mut scan = Scan {
        b: body,
        i: 0,
        numbers: vec![],
        depth: 0,
    };
    let first = scan.token().ok()?;
    scan.value(first).ok()?;
    let (mut out, mut at) = (vec![], 0);
    for (a, b) in scan.numbers {
        let text = std::str::from_utf8(&body[a..b]).ok()?;
        if text.parse::<f64>().is_ok_and(f64::is_infinite) {
            out.extend_from_slice(&body[at..a]);
            out.extend_from_slice(b"0.5");
            at = b;
        }
    }
    (at > 0).then(|| [&out[..], &body[at..]].concat())
}
/// The text of the first JSON token of a valid body, as protojson quotes it in its errors.
pub fn first_token(body: &[u8]) -> String {
    let body = body.trim_ascii_start();
    let end = match body.first() {
        Some(b'"') => {
            let mut scan = Scan {
                b: body,
                i: 1,
                numbers: vec![],
                depth: 0,
            };
            let _ = scan.string();
            scan.i
        }
        Some(b'[' | b'{') => 1,
        _ => body
            .iter()
            .position(|c| !c.is_ascii_alphanumeric() && !matches!(c, b'-' | b'+' | b'.'))
            .unwrap_or(body.len()),
    };
    String::from_utf8_lossy(&body[..end]).into_owned()
}
/// The body with every `-0` written as `0`: serde reads `-0` as a float, which no integer field
/// takes, where Go reads it into an integer as 0. `None` when there is none.
pub fn signless_zeros(body: &[u8]) -> Option<Vec<u8>> {
    if !body.windows(2).any(|w| w == b"-0") {
        return None;
    }
    let mut scan = Scan {
        b: body,
        i: 0,
        numbers: vec![],
        depth: 0,
    };
    let first = scan.token().ok()?;
    scan.value(first).ok()?;
    let (mut out, mut at) = (vec![], 0);
    for (a, b) in scan.numbers {
        if &body[a..b] == b"-0" {
            out.extend_from_slice(&body[at..a]);
            out.push(b'0');
            at = b;
        }
    }
    (at > 0).then(|| [&out[..], &body[at..]].concat())
}
/// The JSON a `json.RawMessage` field named `key` takes from the body, as written.
pub fn member(body: &[u8], key: &str) -> Option<String> {
    match Doc::read(body).ok()? {
        Doc::Object(items) => items
            .iter()
            .rev()
            .find(|(k, _)| k.eq_ignore_ascii_case(key))
            .map(|(_, v)| v.encode()),
        _ => None,
    }
}
/// What `json.Unmarshal` leaves in a struct of `fields`, or the error it answers.
pub fn unmarshal(raw: &[u8], path: &str, top: &str, fields: Fields) -> Checked {
    let doc = Doc::read(raw).map_err(|e| e.to_string())?;
    decode(&doc, path, top, fields)
}
pub fn bind_as(body: &[u8], name: &str, path: &str, top: &str, fields: Fields) -> Result {
    let doc = Doc::read(body).map_err(|_| match syntax(body) {
        Some(m) if m == "EOF" || m == "unexpected EOF" => err(400, &cut().unwrap_or(m)),
        Some(m) => err(400, &m),
        None => invalid(),
    })?;
    let mut out = decode(&doc, path, top, fields).map_err(|e| err(400, &e))?;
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
        let hex = s
            .get(i + 1..i + 3)
            .filter(|h| h.bytes().all(|c| c.is_ascii_hexdigit()));
        let Some(byte) = hex.and_then(|h| u8::from_str_radix(h, 16).ok()) else {
            return s.into();
        };
        out.push(byte);
        i += 3
    }
    String::from_utf8_lossy(&out).into_owned()
}
/// gin's c.Data: the body with its Content-Type and, when it is not empty, an explicit Content-Length.
pub fn data(status: u16, content_type: &str, body: impl Into<axum::body::Bytes>) -> Response {
    let body: axum::body::Bytes = body.into();
    let mut response = Response::new(axum::body::Body::from(body.clone()));
    *response.status_mut() = StatusCode::from_u16(status).unwrap();
    let headers = response.headers_mut();
    headers.insert(
        "content-type",
        axum::http::HeaderValue::from_str(content_type).unwrap(),
    );
    if !body.is_empty() {
        headers.insert("content-length", body.len().into());
    }
    response
}

#[cfg(test)]
mod tests {
    #[test]
    fn the_scanner_stops_where_go_does() {
        let scan = std::thread::Builder::new()
            .stack_size(crate::STACK)
            .spawn(scan);
        scan.unwrap().join().unwrap();
    }
    fn scan() {
        let nested = |n: usize| format!("{{\"a\":{}{}}}", "[".repeat(n - 1), "]".repeat(n - 1));
        assert_eq!(super::syntax(nested(10000).as_bytes()), None);
        assert_eq!(
            super::syntax(nested(10001).as_bytes()).as_deref(),
            Some("invalid character '[' exceeded max depth")
        );
        assert_eq!(
            super::syntax("[".repeat(4 << 20).as_bytes()).as_deref(),
            Some("invalid character '[' exceeded max depth")
        );
    }
}
