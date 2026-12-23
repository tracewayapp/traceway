//! protojson.Unmarshal with DiscardUnknown: OTLP JSON to the wire format prost reads, driven by the
//! same schema as `protowire`. What it takes, what it refuses and the text of the refusal are
//! protobuf-go's, so an exporter gets the same answer from both servers.
use crate::protowire::{Field, K, Msg, put_varint};
use base64::{Engine, alphabet, engine::general_purpose as base64_engine};
use std::collections::BTreeMap;

const PREFIX: &str = "failed to unmarshal JSON: proto: ";
const EOF: &str = "unexpected EOF";
const DEPTH: usize = 10_000;

#[derive(Clone, Copy, PartialEq, Debug)]
enum Kind {
    Start,
    Eof,
    Null,
    Bool,
    Number,
    String,
    Name,
    ObjectOpen,
    ObjectClose,
    ArrayOpen,
    ArrayClose,
    Comma,
}
#[derive(Clone)]
struct Token<'a> {
    kind: Kind,
    at: usize,
    raw: &'a [u8],
    text: String,
}
type Read<T> = Result<T, String>;

struct Decoder<'a> {
    data: &'a [u8],
    at: usize,
    last: Kind,
    open: Vec<Kind>,
    peeked: Option<Token<'a>>,
    /// The ids of a span or a log record are hexadecimal, where protojson has base64.
    hex_ids: bool,
}

fn part_of_word(c: u8) -> bool {
    c.is_ascii_alphanumeric() || matches!(c, b'-' | b'+' | b'.' | b'_')
}
/// Looks no further than that character: this runs for every field of a body of megabytes.
fn first_char(b: &[u8]) -> Option<char> {
    let chunk = b[..b.len().min(4)].utf8_chunks().next()?;
    Some(
        chunk
            .valid()
            .chars()
            .next()
            .unwrap_or(char::REPLACEMENT_CHARACTER),
    )
}
fn digits(b: &[u8]) -> usize {
    b.iter().take_while(|c| c.is_ascii_digit()).count()
}
/// Sign, integer, fraction and exponent of a number.
type Parts<'a> = (bool, &'a [u8], &'a [u8], &'a [u8]);
/// The number `b` starts with, and its length.
fn number(b: &[u8]) -> Option<(Parts<'_>, usize)> {
    let negative = b.first() == Some(&b'-');
    let mut n = usize::from(negative);
    let whole = match b.get(n)? {
        b'0' => &b[n + 1..n + 1],
        b'1'..=b'9' => &b[n..n + digits(&b[n..])],
        _ => return None,
    };
    n += whole.len().max(1);
    let mut fraction = &b[..0];
    if b.get(n) == Some(&b'.') && digits(&b[n + 1..]) > 0 {
        fraction = &b[n + 1..n + 1 + digits(&b[n + 1..])];
        n += 1 + fraction.len();
    }
    let mut exponent = &b[..0];
    if matches!(b.get(n), Some(b'e' | b'E')) && b.len() > n + 1 {
        let sign = usize::from(matches!(b[n + 1], b'+' | b'-'));
        if b.len() == n + 1 + sign {
            return None;
        }
        exponent = &b[n + 1..n + 1 + sign + digits(&b[n + 1 + sign..])];
        n += 1 + exponent.len();
    }
    if b.get(n).is_some_and(|c| part_of_word(*c)) {
        return None;
    }
    Some(((negative, whole, fraction, exponent), n))
}
/// A number written as an integer when it is one: `1e3` and `5.0` are.
fn integer(raw: &[u8]) -> Option<i128> {
    let ((negative, whole, fraction, exponent), _) = number(raw)?;
    let fraction = &fraction[..fraction
        .iter()
        .rposition(|c| *c != b'0')
        .map_or(0, |i| i + 1)];
    if whole.is_empty() && fraction.is_empty() {
        return Some(0);
    }
    let text = |b| std::str::from_utf8(b).unwrap_or_default();
    let exponent: i32 = match text(exponent) {
        "" => 0,
        e => e.parse().ok()?,
    };
    let mut out = whole.to_vec();
    if exponent >= 0 {
        let shift = exponent as usize;
        if fraction.len() > shift || whole.len() + shift > 20 {
            return None;
        }
        out.extend_from_slice(fraction);
        out.resize(out.len() + shift - fraction.len(), b'0');
    } else {
        let point = whole
            .len()
            .checked_sub(exponent.unsigned_abs() as usize)
            .filter(|_| fraction.is_empty())?;
        if out.split_off(point).iter().any(|c| *c != b'0') {
            return None;
        }
    }
    let value: i128 = text(&out).parse().ok()?;
    Some(if negative { -value } else { value })
}

impl<'a> Decoder<'a> {
    fn new(data: &'a [u8], hex_ids: bool) -> Self {
        Self {
            data,
            at: 0,
            last: Kind::Start,
            open: vec![],
            peeked: None,
            hex_ids,
        }
    }
    fn place(&self, at: usize) -> String {
        let before = &self.data[..at];
        let line = before.iter().filter(|c| **c == b'\n').count() + 1;
        let start = before
            .iter()
            .rposition(|c| *c == b'\n')
            .map_or(0, |i| i + 1);
        let column = String::from_utf8_lossy(&before[start..]).chars().count() + 1;
        format!("(line {line}:{column}): ")
    }
    fn syntax(&self, at: usize, message: &str) -> String {
        format!("syntax error {}{message}", self.place(at))
    }
    fn unexpected(&self, token: &Token) -> String {
        let raw = String::from_utf8_lossy(token.raw);
        self.syntax(token.at, &format!("unexpected token {raw}"))
    }
    fn skip_space(&mut self) {
        let rest = &self.data[self.at..];
        self.at += rest
            .iter()
            .take_while(|c| matches!(c, b' ' | b'\n' | b'\r' | b'\t'))
            .count();
    }
    fn take(&mut self, kind: Kind, len: usize, text: String) -> Token<'a> {
        let (at, data) = (self.at, self.data);
        self.at += len;
        self.skip_space();
        Token {
            kind,
            at,
            raw: &data[at..at + len],
            text,
        }
    }
    fn next(&mut self) -> Read<Token<'a>> {
        self.skip_space();
        let rest = &self.data[self.at..];
        let word = |w: &str| {
            rest.starts_with(w.as_bytes()) && !rest.get(w.len()).is_some_and(|c| part_of_word(*c))
        };
        let (kind, len) = match rest.first() {
            None => (Kind::Eof, 0),
            Some(b'n') if word("null") => (Kind::Null, 4),
            Some(b't') if word("true") => (Kind::Bool, 4),
            Some(b'f') if word("false") => (Kind::Bool, 5),
            Some(b'-' | b'0'..=b'9') if number(rest).is_some() => {
                (Kind::Number, number(rest).map_or(0, |n| n.1))
            }
            Some(b'"') => {
                let (text, len) = self.string()?;
                return Ok(self.take(Kind::String, len, text));
            }
            Some(b'{') => (Kind::ObjectOpen, 1),
            Some(b'}') => (Kind::ObjectClose, 1),
            Some(b'[') => (Kind::ArrayOpen, 1),
            Some(b']') => (Kind::ArrayClose, 1),
            Some(b',') => (Kind::Comma, 1),
            Some(_) => {
                let len = match rest
                    .iter()
                    .take(32)
                    .take_while(|c| part_of_word(**c))
                    .count()
                {
                    0 => match first_char(rest) {
                        Some(char::REPLACEMENT_CHARACTER) | None => 1,
                        Some(c) => c.len_utf8(),
                    },
                    n => n,
                };
                let found = String::from_utf8_lossy(&rest[..len]);
                return Err(self.syntax(self.at, &format!("invalid value {found}")));
            }
        };
        Ok(self.take(kind, len, String::new()))
    }
    fn string(&self) -> Read<(String, usize)> {
        let b = &self.data[self.at..];
        let refuse = |message: String| self.syntax(self.at, &message);
        let escape = |b: &[u8]| {
            let quoted: String = String::from_utf8_lossy(b)
                .chars()
                .map(|c| match c {
                    '"' => "\\\"".into(),
                    c => crate::gobind::go_escape(c),
                })
                .collect();
            refuse(format!("invalid escape code \"{quoted}\" in string"))
        };
        let unit = |at: usize| {
            let hex = b.get(at + 2..at + 6)?;
            hex.iter().all(u8::is_ascii_hexdigit).then_some(())?;
            u32::from_str_radix(std::str::from_utf8(hex).ok()?, 16).ok()
        };
        let mut out = String::new();
        let mut i = 1;
        loop {
            let plain = b[i..]
                .iter()
                .take_while(|c| **c >= b' ' && **c != b'"' && **c != b'\\')
                .count();
            match std::str::from_utf8(&b[i..i + plain]) {
                Ok(text) => out += text,
                Err(_) => return Err(refuse("invalid UTF-8 in string".into())),
            }
            i += plain;
            let c = match b.get(i) {
                None => return Err(EOF.into()),
                Some(b'"') => return Ok((out, i + 1)),
                Some(b'\\') => *b.get(i + 1).ok_or(EOF)?,
                Some(_) => {
                    let found = crate::gobind::quote_char(&b[i..]);
                    return Err(refuse(format!("invalid character {found} in string")));
                }
            };
            let plain = match c {
                b'"' | b'\\' | b'/' => c as char,
                b'b' => '\x08',
                b'f' => '\x0c',
                b'n' => '\n',
                b'r' => '\r',
                b't' => '\t',
                b'u' => {
                    if b.len() < i + 6 {
                        return Err(EOF.into());
                    }
                    let first = unit(i).ok_or_else(|| escape(&b[i..i + 6]))?;
                    i += 4;
                    if (0xd800..0xe000).contains(&first) {
                        i += 2;
                        if b.len() < i + 6 {
                            return Err(EOF.into());
                        }
                        let low = unit(i)
                            .filter(|low| {
                                b[i..].starts_with(b"\\u") && (0xdc00..0xe000).contains(low)
                            })
                            .filter(|_| first < 0xdc00)
                            .ok_or_else(|| escape(&b[i..i + 6]))?;
                        i += 4;
                        char::from_u32(0x10000 + ((first - 0xd800) << 10) + (low - 0xdc00))
                    } else {
                        char::from_u32(first)
                    }
                    .unwrap_or(char::REPLACEMENT_CHARACTER)
                }
                _ => return Err(escape(&b[i..i + 2])),
            };
            out.push(plain);
            i += 2;
        }
    }
    fn value_next(&self) -> bool {
        match self.open.last() {
            None => self.last == Kind::Start,
            Some(Kind::ObjectOpen) => self.last == Kind::Name,
            _ => matches!(self.last, Kind::ArrayOpen | Kind::Comma),
        }
    }
    fn read(&mut self) -> Read<Token<'a>> {
        if let Some(token) = self.peeked.take() {
            return Ok(token);
        }
        loop {
            let mut token = self.next()?;
            let after_value = matches!(
                self.last,
                Kind::Null
                    | Kind::Bool
                    | Kind::Number
                    | Kind::String
                    | Kind::ObjectClose
                    | Kind::ArrayClose
            );
            let fits = match token.kind {
                Kind::Eof if self.open.is_empty() => true,
                Kind::Eof => return Err(EOF.into()),
                Kind::String if !self.value_next() => {
                    if !matches!(self.last, Kind::ObjectOpen | Kind::Comma) {
                        return Err(self.unexpected(&token));
                    }
                    let next = first_char(&self.data[self.at..]).ok_or(EOF)?;
                    if next != ':' {
                        return Err(self.syntax(
                            self.at,
                            &format!("unexpected character {next}, missing \":\" after field name"),
                        ));
                    }
                    self.at += 1;
                    self.skip_space();
                    token.kind = Kind::Name;
                    true
                }
                Kind::ObjectClose => {
                    self.last != Kind::Name
                        && self.last != Kind::Comma
                        && self.open.pop() == Some(Kind::ObjectOpen)
                }
                Kind::ArrayClose => {
                    self.last != Kind::Comma && self.open.pop() == Some(Kind::ArrayOpen)
                }
                Kind::Comma => !self.open.is_empty() && after_value,
                _ => self.value_next(),
            };
            if !fits {
                return Err(self.unexpected(&token));
            }
            if matches!(token.kind, Kind::ObjectOpen | Kind::ArrayOpen) {
                self.open.push(token.kind);
            }
            self.last = token.kind;
            if token.kind != Kind::Comma {
                return Ok(token);
            }
        }
    }
    fn peek(&mut self) -> Read<Kind> {
        let token = self.read()?;
        let kind = token.kind;
        self.peeked = Some(token);
        Ok(kind)
    }
    fn skip_value(&mut self) -> Read<()> {
        let mut open = 0;
        loop {
            match self.read()?.kind {
                Kind::ObjectOpen | Kind::ArrayOpen => {
                    open += 1;
                    if open > DEPTH {
                        return Err("exceeded max recursion depth".into());
                    }
                }
                Kind::ObjectClose | Kind::ArrayClose => open -= 1,
                Kind::Eof => return Err(EOF.into()),
                _ => {}
            }
            if open == 0 && self.last != Kind::Name {
                return Ok(());
            }
        }
    }
    fn message(&mut self, schema: &Msg, depth: usize, out: &mut Vec<u8>) -> Read<()> {
        if depth > DEPTH {
            return Err("exceeded max recursion depth".into());
        }
        let open = self.read()?;
        if open.kind != Kind::ObjectOpen {
            return Err(self.unexpected(&open));
        }
        let mut seen = 0u64;
        let mut chosen = false;
        loop {
            let name = self.read()?;
            match name.kind {
                Kind::ObjectClose => return Ok(()),
                Kind::Name => {}
                _ => return Err(self.unexpected(&name)),
            }
            let Some(field) = field(schema, &name.text) else {
                self.skip_value()?;
                continue;
            };
            let refuse = |d: &Self, what: String| Err(format!("{}{what}", d.place(name.at)));
            let raw = String::from_utf8_lossy(name.raw);
            if seen >> field.0 & 1 == 1 {
                return refuse(self, format!("duplicate field {raw}"));
            }
            seen |= 1 << field.0;
            if matches!(self.peek(), Ok(Kind::Null)) {
                self.read()?;
                continue;
            }
            if !field.2 {
                if !field.5.is_empty() && std::mem::replace(&mut chosen, true) {
                    let what = format!("error parsing {raw}, oneof {} is already set", field.5);
                    return refuse(self, what);
                }
                self.value(field, depth, out)?;
                continue;
            }
            let open = self.read()?;
            if open.kind != Kind::ArrayOpen {
                return Err(self.unexpected(&open));
            }
            while self.peek()? != Kind::ArrayClose {
                self.value(field, depth, out)?;
            }
            self.read()?;
        }
    }
    fn value(&mut self, field: &Field, depth: usize, out: &mut Vec<u8>) -> Read<()> {
        let &(number, kind, _, sub, name, _, names) = field;
        let mut bytes = |wire: u64, data: &[u8]| {
            put_varint(out, number << 3 | wire);
            if wire == 2 {
                put_varint(out, data.len() as u64);
            }
            out.extend_from_slice(data);
        };
        if let Some(sub) = sub {
            let mut inner = vec![];
            self.message(sub, depth + 1, &mut inner)?;
            bytes(2, &inner);
            return Ok(());
        }
        let token = self.read()?;
        let varint = |v: u64| {
            let mut out = vec![];
            put_varint(&mut out, v);
            out
        };
        let whole = |min: i128, max: i128| {
            scalar(&token)
                .and_then(integer)
                .filter(|v| (min..=max).contains(v))
        };
        let signed = || whole(i64::MIN.into(), i64::MAX.into()).map(|v| v as i64);
        let int32 = || whole(i32::MIN.into(), i32::MAX.into()).map(|v| v as i64);
        let encoded = match kind {
            K::Bool if token.kind == Kind::Bool => {
                Some((0, varint(u64::from(token.raw == b"true"))))
            }
            K::Int32 => int32().map(|v| (0, varint(v as u64))),
            K::Sint32 => int32().map(|v| (0, varint((v << 1 ^ v >> 63) as u32 as u64))),
            K::Int64 => signed().map(|v| (0, varint(v as u64))),
            K::Sfixed64 => signed().map(|v| (1, v.to_le_bytes().to_vec())),
            K::Uint32 => whole(0, u32::MAX.into()).map(|v| (0, varint(v as u64))),
            K::Fixed32 => whole(0, u32::MAX.into()).map(|v| (5, (v as u32).to_le_bytes().to_vec())),
            K::Uint64 => whole(0, u64::MAX.into()).map(|v| (0, varint(v as u64))),
            K::Fixed64 => whole(0, u64::MAX.into()).map(|v| (1, (v as u64).to_le_bytes().to_vec())),
            K::Double => float(&token).map(|v| (1, v.to_le_bytes().to_vec())),
            K::String if token.kind == Kind::String => Some((2, token.text.clone().into_bytes())),
            K::Bytes if token.kind == Kind::String => {
                let id = matches!(name, "trace_id" | "span_id" | "parent_span_id");
                if self.hex_ids && id {
                    hex::decode(&token.text).ok()
                } else {
                    unbase64(&token.text)
                }
                .map(|v| (2, v))
            }
            K::Enum if token.kind == Kind::String => {
                match names.iter().find(|(n, _)| *n == token.text) {
                    Some((_, v)) => Some((0, varint(*v as i64 as u64))),
                    None => return Ok(()),
                }
            }
            K::Enum if token.kind == Kind::Number => int32().map(|v| (0, varint(v as u64))),
            _ => None,
        };
        let Some((wire, data)) = encoded else {
            let raw = String::from_utf8_lossy(token.raw);
            return Err(format!(
                "{}invalid value for {} field {}: {raw}",
                self.place(token.at),
                kind_name(kind),
                camel(name)
            ));
        };
        bytes(wire, &data);
        Ok(())
    }
    fn run(mut self, schema: &Msg) -> Read<Vec<u8>> {
        let mut out = Vec::with_capacity(self.data.len() / 2);
        self.message(schema, 1, &mut out)?;
        let end = self.read()?;
        if end.kind != Kind::Eof {
            return Err(self.unexpected(&end));
        }
        Ok(out)
    }
}
/// The text of a number, which may stand in a string.
fn scalar<'a>(token: &'a Token) -> Option<&'a [u8]> {
    match token.kind {
        Kind::Number => Some(token.raw),
        Kind::String => {
            let raw = token.text.as_bytes();
            number(raw).filter(|(_, n)| *n == raw.len()).map(|_| raw)
        }
        _ => None,
    }
}
fn float(token: &Token) -> Option<f64> {
    if token.kind == Kind::String {
        match token.text.as_str() {
            // The bits of Go's math.NaN, so both servers store the same payload.
            "NaN" => return Some(f64::from_bits(0x7ff8_0000_0000_0001)),
            "Infinity" => return Some(f64::INFINITY),
            "-Infinity" => return Some(f64::NEG_INFINITY),
            _ => {}
        }
    }
    let text = std::str::from_utf8(scalar(token)?).ok()?;
    text.parse().ok().filter(|v: &f64| v.is_finite())
}
fn unbase64(text: &str) -> Option<Vec<u8>> {
    use base64::engine::DecodePaddingMode::{RequireCanonical, RequireNone};
    let alphabet = if text.contains(['-', '_']) {
        &alphabet::URL_SAFE
    } else {
        &alphabet::STANDARD
    };
    let config = base64_engine::GeneralPurposeConfig::new()
        .with_decode_allow_trailing_bits(true)
        .with_decode_padding_mode(if text.len().is_multiple_of(4) {
            RequireCanonical
        } else {
            RequireNone
        });
    let text: String = text.chars().filter(|c| !matches!(c, '\r' | '\n')).collect();
    base64_engine::GeneralPurpose::new(alphabet, config)
        .decode(text)
        .ok()
}
fn camel(name: &str) -> String {
    let mut words = name.split('_');
    let mut out = words.next().unwrap_or_default().to_owned();
    for word in words {
        let (first, rest) = word.split_at_checked(1).unwrap_or((word, ""));
        out += &first.to_ascii_uppercase();
        out += rest;
    }
    out
}
/// A field answers to its JSON name and to its name in the .proto file.
fn field<'a>(schema: &'a Msg, name: &str) -> Option<&'a Field> {
    let is_camel = |field: &Field| {
        let mut left = name.bytes();
        let mut upper = false;
        for c in field.4.bytes() {
            if c == b'_' {
                upper = true;
                continue;
            }
            let c = if std::mem::take(&mut upper) {
                c.to_ascii_uppercase()
            } else {
                c
            };
            if left.next() != Some(c) {
                return false;
            }
        }
        left.next().is_none()
    };
    schema.0.iter().find(|f| f.4 == name || is_camel(f))
}
fn kind_name(kind: K) -> &'static str {
    match kind {
        K::Bool => "bool",
        K::Bytes => "bytes",
        K::Double => "double",
        K::Enum => "enum",
        K::Fixed32 => "fixed32",
        K::Fixed64 => "fixed64",
        K::Int32 => "int32",
        K::Int64 => "int64",
        K::Message => "message",
        K::Sfixed64 => "sfixed64",
        K::Sint32 => "sint32",
        K::String => "string",
        K::Uint32 => "uint32",
        K::Uint64 => "uint64",
    }
}

/// Go reads traces and logs into maps first, to turn their hexadecimal ids into protojson's base64:
/// there the last of two equal keys wins, and what is no JSON is refused in encoding/json's words.
/// `None` when the text cannot be read that way here.
fn normalize(schema: &Msg, raw: &str) -> Result<Option<String>, String> {
    use serde_json::value::RawValue;
    let kind = |raw: &str| match raw.as_bytes().first() {
        Some(b'{') => "object",
        Some(b'[') => "array",
        Some(b'"') => "string",
        Some(b't' | b'f') => "bool",
        _ => "number",
    };
    let refuse = |raw: &str, into: &str| {
        Err(format!(
            "json: cannot unmarshal {} into Go value of type {into}",
            kind(raw)
        ))
    };
    if raw == "null" {
        return Ok(Some("null".into()));
    }
    if !raw.starts_with('{') {
        return refuse(raw, "map[string]jsontext.Value");
    }
    let Ok(object) = crate::go_json::from_str::<BTreeMap<String, Box<RawValue>>>(raw) else {
        return Ok(None);
    };
    let mut out = vec![];
    for (key, value) in object {
        let mut text = value.get().to_owned();
        if let Some(field) = field(schema, &key) {
            let id = matches!(field.4, "trace_id" | "span_id" | "parent_span_id");
            if field.1 == K::Bytes && id {
                let id = match kind(&text) {
                    _ if text == "null" => String::new(),
                    "string" => match serde_json::from_str::<String>(&text) {
                        Ok(id) => id,
                        Err(_) => return Ok(None),
                    },
                    _ => return refuse(&text, "string"),
                };
                let id = hex::decode(id).map_err(|_| format!("invalid hexadecimal {key}"))?;
                text = format!("\"{}\"", base64_engine::STANDARD.encode(id));
            } else if let Some(sub) = field.3
                && matches!(
                    field.4,
                    "resource_spans"
                        | "scope_spans"
                        | "spans"
                        | "links"
                        | "resource_logs"
                        | "scope_logs"
                        | "log_records"
                )
                && text != "null"
            {
                if !text.starts_with('[') {
                    return refuse(&text, "[]jsontext.Value");
                }
                let Ok(items) = crate::go_json::from_str::<Vec<Box<RawValue>>>(&text) else {
                    return Ok(None);
                };
                let mut parts = vec![];
                for item in items {
                    match normalize(sub, item.get())? {
                        Some(item) => parts.push(item),
                        None => return Ok(None),
                    }
                }
                text = format!("[{}]", parts.join(","));
            }
        }
        out.push(format!("{}:{text}", serde_json::Value::from(key)));
    }
    Ok(Some(format!("{{{}}}", out.join(","))))
}
fn syntax(data: &[u8]) -> Option<String> {
    if let Some(message) = crate::gobind::syntax(data) {
        return Some(match message.as_str() {
            "EOF" | "unexpected EOF" => "unexpected end of JSON input".into(),
            _ => message,
        });
    }
    let mut values =
        serde_json::Deserializer::from_slice(data).into_iter::<serde::de::IgnoredAny>();
    values.next()?.ok()?;
    let rest = data[values.byte_offset()..].trim_ascii_start();
    (!rest.is_empty()).then(|| {
        let found = crate::gobind::quote_char(rest);
        format!("invalid character {found} after top-level value")
    })
}

/// The wire form of an OTLP JSON body, or the error the Go server answers with.
pub fn decode(schema: &Msg, data: &[u8], hex_ids: bool) -> Result<Vec<u8>, String> {
    let refused = match Decoder::new(data, hex_ids).run(schema) {
        Err(e) if hex_ids => e,
        read => return read.map_err(|e| format!("{PREFIX}{e}")),
    };
    let first = |e: String| format!("failed to decode OTLP JSON: {e}");
    if let Some(message) = syntax(data) {
        return Err(first(message));
    }
    let text = std::str::from_utf8(data).ok().map(str::trim_ascii);
    match text.map_or(Ok(None), |text| normalize(schema, text)) {
        Err(e) => Err(first(e)),
        Ok(None) => Err(format!("{PREFIX}{refused}")),
        Ok(Some(text)) => Decoder::new(text.as_bytes(), false)
            .run(schema)
            .map_err(|e| format!("{PREFIX}{e}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use opentelemetry_proto::tonic::collector::{
        metrics::v1::ExportMetricsServiceRequest, trace::v1::ExportTraceServiceRequest,
    };
    use opentelemetry_proto::tonic::common::v1::any_value::Value;
    use prost::Message;

    const SPAN: &str = r#"{"resourceSpans":[{"scopeSpans":[{"spans":[{"traceId":"1234567890abcdef1234567890abcdef","spanId":"0000000000000001",@}]}]}]}"#;

    fn read(schema: &Msg, body: &str, hex_ids: bool) -> Result<Vec<u8>, String> {
        decode(schema, body.as_bytes(), hex_ids)
    }
    fn span(field: &str) -> Result<opentelemetry_proto::tonic::trace::v1::Span, String> {
        let wire = read(&crate::protowire::TRACES, &SPAN.replace('@', field), true)?;
        let mut request = ExportTraceServiceRequest::decode(&wire[..]).unwrap();
        Ok(request.resource_spans[0].scope_spans[0].spans.remove(0))
    }

    #[test]
    fn takes_what_protojson_takes() {
        for (field, start) in [
            (r#""startTimeUnixNano":"5""#, 5),
            (r#""start_time_unix_nano":5"#, 5),
            (r#""startTimeUnixNano":5.0"#, 5),
            (r#""startTimeUnixNano":"1.5e18""#, 1_500_000_000_000_000_000),
            (r#""startTimeUnixNano":1.5e18"#, 1_500_000_000_000_000_000),
            (
                r#""startTimeUnixNano":null,"name":null,"attributes":null"#,
                0,
            ),
            (r#""startTimeUnixNano":-0,"unknown":[1e999,{"a":"\n"}]"#, 0),
        ] {
            let read = span(field).unwrap_or_else(|e| panic!("{field}: {e}"));
            assert_eq!(read.start_time_unix_nano, start, "{field}");
            assert_eq!(read.span_id, [0, 0, 0, 0, 0, 0, 0, 1]);
        }
        for (field, kind) in [("2.0", 2), ("\"SPAN_KIND_SERVER\"", 2), ("\"NEW_KIND\"", 0)] {
            assert_eq!(span(&format!("\"kind\":{field}")).unwrap().kind, kind);
        }
        let value = |v: &str| {
            let text = format!(r#""attributes":[{{"key":"a","value":{{{v}}}}}]"#);
            let read = span(&text).unwrap_or_else(|e| panic!("{v}: {e}"));
            read.attributes[0].value.clone().unwrap().value.unwrap()
        };
        assert_eq!(
            value(r#""doubleValue":"-Infinity""#),
            Value::DoubleValue(f64::NEG_INFINITY)
        );
        assert_eq!(value(r#""doubleValue":"1.5""#), Value::DoubleValue(1.5));
        assert_eq!(value(r#""intValue":"1e3""#), Value::IntValue(1000));
        assert_eq!(
            value(r#""intValue":"-9223372036854775808""#),
            Value::IntValue(i64::MIN)
        );
        assert_eq!(
            value(r#""bytesValue":"aGk""#),
            Value::BytesValue(b"hi".to_vec())
        );
        assert_eq!(
            value(r#""bytesValue":"-_8=""#),
            Value::BytesValue(vec![0xfb, 0xff])
        );
        assert_eq!(
            value(r#""stringValue":"\ud83d\ude00\u0000""#),
            Value::StringValue("\u{1f600}\0".into())
        );
    }

    #[test]
    fn keeps_a_histogram_named_and_quoted_like_protojson_writes_it() {
        let body = r#"{"resourceMetrics":[{"scopeMetrics":[{"metrics":[{"name":"h","histogram":{
            "dataPoints":[{"count":"3","sum":5.5,"bucketCounts":["1",2,3.0],"explicitBounds":[1,"2.5"],"attributes":null}],
            "aggregationTemporality":"AGGREGATION_TEMPORALITY_DELTA"}}]}]}]}"#;
        let wire = read(&crate::protowire::METRICS, body, false).unwrap();
        let request = ExportMetricsServiceRequest::decode(&wire[..]).unwrap();
        let metric = &request.resource_metrics[0].scope_metrics[0].metrics[0];
        let Some(opentelemetry_proto::tonic::metrics::v1::metric::Data::Histogram(h)) =
            &metric.data
        else {
            panic!("no histogram");
        };
        let point = &h.data_points[0];
        assert_eq!(
            (h.aggregation_temporality, point.count, point.sum),
            (1, 3, Some(5.5))
        );
        assert_eq!(
            (
                point.min,
                &point.bucket_counts[..],
                &point.explicit_bounds[..]
            ),
            (None, &[1, 2, 3][..], &[1., 2.5][..])
        );
    }

    #[test]
    fn the_last_of_two_equal_keys_wins_where_ids_are_read() {
        assert_eq!(span(r#""name":"a","name":"b""#).unwrap().name, "b");
        let twice = r#"{"resourceMetrics":[],"resourceMetrics":[]}"#;
        assert_eq!(
            read(&crate::protowire::METRICS, twice, false).unwrap_err(),
            "failed to unmarshal JSON: proto: (line 1:23): duplicate field \"resourceMetrics\""
        );
    }

    #[test]
    fn refuses_in_the_words_of_the_go_server() {
        for (body, want) in [
            (
                "",
                "failed to decode OTLP JSON: unexpected end of JSON input",
            ),
            (
                "{",
                "failed to decode OTLP JSON: unexpected end of JSON input",
            ),
            (
                "{}x",
                "failed to decode OTLP JSON: invalid character 'x' after top-level value",
            ),
            (
                "[]",
                "failed to decode OTLP JSON: json: cannot unmarshal array into Go value of type map[string]jsontext.Value",
            ),
            (
                "null",
                "failed to unmarshal JSON: proto: syntax error (line 1:1): unexpected token null",
            ),
            (
                r#"{"resourceSpans":{}}"#,
                "failed to decode OTLP JSON: json: cannot unmarshal object into Go value of type []jsontext.Value",
            ),
            (
                r#"{"resourceSpans":[null]}"#,
                "failed to unmarshal JSON: proto: syntax error (line 1:19): unexpected token null",
            ),
            (
                r#"{"resourceSpans":[{"scopeSpans":[{"spans":[{"traceId":"zz"}]}]}]}"#,
                "failed to decode OTLP JSON: invalid hexadecimal traceId",
            ),
            (
                r#"{"resourceSpans":[{"scopeSpans":[{"spans":[{"traceId":5}]}]}]}"#,
                "failed to decode OTLP JSON: json: cannot unmarshal number into Go value of type string",
            ),
        ] {
            assert_eq!(
                read(&crate::protowire::TRACES, body, true).unwrap_err(),
                want,
                "{body}"
            );
        }
        for (body, want) in [
            ("", "syntax error (line 1:1): unexpected token "),
            (" \n", "syntax error (line 2:1): unexpected token "),
            ("{", "unexpected EOF"),
            ("{}x", "syntax error (line 1:3): invalid value x"),
            (
                r#"{"resourceMetrics":{}}"#,
                "syntax error (line 1:20): unexpected token {",
            ),
            (
                r#"{"resourceMetrics":[{"scopeMetrics":[{"metrics":[{"gauge":{},"sum":{}}]}]}]}"#,
                "(line 1:62): error parsing \"sum\", oneof opentelemetry.proto.metrics.v1.Metric.data is already set",
            ),
            (
                r#"{"resourceMetrics":[{"scopeMetrics":[{"metrics":[{"sum":{"isMonotonic":"true"}}]}]}]}"#,
                "(line 1:72): invalid value for bool field isMonotonic: \"true\"",
            ),
        ] {
            let want = format!("{PREFIX}{want}");
            assert_eq!(
                read(&crate::protowire::METRICS, body, false).unwrap_err(),
                want,
                "{body}"
            );
        }
    }
}
