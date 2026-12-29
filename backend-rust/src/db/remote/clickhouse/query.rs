//! Reads, whose rows are decoded one at a time.

use std::{
    borrow::Cow,
    io::{BufRead, BufReader, Read},
};

use base64::{Engine, engine::general_purpose::STANDARD};
use opentelemetry_proto::tonic::trace::v1::{ResourceSpans, ScopeSpans, Span};
use prost::Message;
use rusqlite::{
    Result,
    types::{Value, ValueRef},
};
use serde::de::DeserializeOwned;
use serde_json::Value as Json;

use super::{Answer, Answered, Rows, Store, bind::bind, exception::unavailable, slots::Slot};
use crate::db::remote::{
    failure,
    statement::{Cell, Row},
};
use crate::scope;

const BUFFER: usize = 64 << 10;
/// The columns that make up the `otlp` of the other stores, see `row::Insert`.
const OTLP: (&str, &str) = (
    "SELECT otlp FROM",
    "SELECT base64Encode(resource_pb),base64Encode(scope_pb),base64Encode(span_pb) FROM",
);
/// What statements for all stores say, and what it is here.
const WANTED: [(&str, &str); 3] = [
    OTLP,
    ("otlp DESC", "span_version DESC"),
    ("instr(", "position("),
];

impl Store {
    /// All rows of a statement that takes as long as it needs.
    pub fn query(&self, sql: &str, args: &[Value]) -> Result<Vec<Row>> {
        let mut stream = self.stream(sql, args, None)?;
        let mut rows = vec![];
        while let Some(row) = stream.next()? {
            rows.push(row.clone());
        }
        Ok(rows)
    }

    /// The rows of a read, which the server gives up on after a while.
    pub fn read(&self, sql: &str, args: Vec<Value>) -> Result<Stream> {
        if scope::abandoned() {
            return Err(failure("the client closed the connection"));
        }
        self.stream(sql, &args, Some(self.read_limit()?))
    }

    fn stream(&self, sql: &str, args: &[Value], seconds: Option<u64>) -> Result<Stream> {
        let mut sql = Cow::from(sql);
        for (written, wanted) in WANTED {
            if sql.contains(written) {
                sql = sql.replace(written, wanted).into();
            }
        }
        let is_otlp = sql.starts_with(OTLP.1);
        let (mut sql, mut params) = bind(&sql, args)?;
        if let Some(seconds) = seconds {
            params.push(("max_execution_time".into(), seconds.to_string()));
        }
        sql.push_str(" FORMAT JSONCompactEachRowWithNames");
        let Answer { response, _slot } = self.request(&sql, Rows::default(), &params)?;
        let mut stream = Stream {
            _slot,
            source: BufReader::with_capacity(BUFFER, Answered::new(response)),
            row: Row::default(),
            columns: 0,
            is_otlp,
        };
        if !stream.next_line()? {
            return Err(failure("missing column names"));
        }
        let names: Vec<String> = serde_json::from_slice(&stream.row.bytes).map_err(failure)?;
        stream.columns = names.len();
        stream.row = Row::new(names);
        Ok(stream)
    }
}

pub struct Stream {
    _slot: Slot,
    source: BufReader<Answered>,
    /// The last row, whose bytes start with the line it came in.
    row: Row,
    columns: usize,
    is_otlp: bool,
}

impl Stream {
    fn next_line(&mut self) -> Result<bool> {
        self.row.clear();
        self.source
            .read_until(b'\n', &mut self.row.bytes)
            .map_err(unavailable)?;
        Ok(!self.row.bytes.is_empty())
    }

    pub fn next(&mut self) -> Result<Option<&Row>> {
        if !self.next_line()? {
            return Ok(None);
        }
        if let Err(error) = split(&mut self.row) {
            // ClickHouse >= 25 writes raw exception text mid-stream after the response buffer flushes.
            let mut text = String::from_utf8_lossy(&self.row.bytes).into_owned();
            let mut rest = Vec::new();
            let _ = (&mut self.source).take(4096).read_to_end(&mut rest);
            if !rest.is_empty() {
                text.push_str(&String::from_utf8_lossy(&rest));
            }
            if text.contains("Code: ") && text.contains("Exception") {
                return Err(super::exception::exception(None, 500, &text));
            }
            return Err(failure(error));
        }
        // ClickHouse < 25 appends a mid-stream exception as a single-element JSON array.
        if self.row.cells.len() == 1
            && let Some(Ok(text)) = self.row.value(0).map(|value| value.as_str())
            && text.starts_with("Code: ")
            && text.contains(". DB::")
            && (self.columns != 1 || text.contains("(version "))
        {
            return Err(super::exception::exception(None, 500, text));
        }
        if self.is_otlp {
            let whole = otlp(&self.row)?;
            self.row.clear();
            self.row.push(ValueRef::Blob(&whole));
        }
        Ok(Some(&self.row))
    }
}

/// A stored span, put together again.
fn otlp(parts: &Row) -> Result<Vec<u8>> {
    let mut resource: ResourceSpans = message(parts, 0)?;
    let mut scope: ScopeSpans = message(parts, 1)?;
    let span: Span = message(parts, 2)?;
    scope.spans.push(span);
    resource.scope_spans.push(scope);
    Ok(resource.encode_to_vec())
}

fn message<M: Message + Default>(parts: &Row, column: usize) -> Result<M> {
    let base64 = parts.value(column).and_then(|value| value.as_str().ok());
    let base64 = base64.ok_or_else(|| failure("invalid OTLP columns"))?;
    let bytes = STANDARD.decode(base64).map_err(failure)?;
    M::decode(&*bytes).map_err(failure)
}

/// Finds the cells of a row in its bytes, which are a JSON array. A map or an array becomes the JSON text
/// that the other stores hold for it.
fn split(row: &mut Row) -> Result<(), String> {
    let line = str::from_utf8(row.bytes.trim_ascii()).map_err(|e| e.to_string())?;
    let mut rest = Scan(line.strip_prefix('[').ok_or("not a row")?);
    // Texts that differ from how they were sent go behind the line.
    let behind = row.bytes.len();
    let mut more = String::new();
    let mut add = |text: &str| {
        let start = behind + more.len();
        more.push_str(text);
        Cell::Text(start..start + text.len())
    };
    loop {
        let Found { value, shape } = rest.value().ok_or("a row that does not end")?;
        let start = value.as_ptr().addr() - row.bytes.as_ptr().addr();
        let end = start + value.len();
        row.cells.push(match shape {
            Shape::Plain => Cell::Text(start + 1..end - 1),
            Shape::Usual => Cell::Text(start..end),
            Shape::Text => add(&parsed::<String>(value)?),
            Shape::Nested => add(&parsed::<Json>(value)?.to_string()),
            Shape::Word => match value {
                "null" => Cell::Null,
                "true" => Cell::Integer(1),
                "false" => Cell::Integer(0),
                _ => number(value)?,
            },
        });
        match rest.token() {
            Some(b',') => {}
            Some(b']') if rest.0.is_empty() => break,
            _ => return Err("a row that is no array".into()),
        }
    }
    row.bytes.extend_from_slice(more.as_bytes());
    Ok(())
}

fn parsed<T: DeserializeOwned>(json: &str) -> Result<T, String> {
    serde_json::from_str(json).map_err(|error| error.to_string())
}

/// What is left of a line.
struct Scan<'a>(&'a str);

struct Found<'a> {
    value: &'a str,
    shape: Shape,
}

enum Shape {
    /// A text without escapes.
    Plain,
    Text,
    /// A map that holds only texts without escapes, and each key once, which is sure when they are sorted.
    /// Reading it as JSON and writing it again would not change it.
    Usual,
    /// Any other map or array.
    Nested,
    /// A number, or a name such as `null`.
    Word,
}

impl<'a> Scan<'a> {
    fn token(&mut self) -> Option<u8> {
        self.0 = self.0.trim_ascii_start();
        let token = *self.0.as_bytes().first()?;
        // It is no part of a longer character wherever a line is well formed.
        self.0 = self.0.get(1..)?;
        Some(token)
    }

    /// The next value of an array, whose inside is only looked at as far as it takes to find the end.
    fn value(&mut self) -> Option<Found<'a>> {
        self.0 = self.0.trim_ascii_start();
        let bytes = self.0.as_bytes();
        let (end, shape) = match bytes.first()? {
            b'"' => match text_end(bytes, 0)? {
                (end, false) => (end, Shape::Plain),
                (end, true) => (end, Shape::Text),
            },
            b'{' if let Some(end) = usual_end(bytes) => (end, Shape::Usual),
            b'{' | b'[' => (nested_end(bytes)?, Shape::Nested),
            _ => {
                let end = bytes.iter().position(|b| matches!(b, b',' | b']' | b' '))?;
                (end, Shape::Word)
            }
        };
        let (value, rest) = self.0.split_at_checked(end)?;
        self.0 = rest;
        Some(Found { value, shape })
    }
}

/// Where the text ends whose first quote is at `start`, and whether it has escapes.
fn text_end(bytes: &[u8], start: usize) -> Option<(usize, bool)> {
    let (mut at, mut has_escapes) = (start + 1, false);
    loop {
        at += memchr::memchr2(b'"', b'\\', bytes.get(at..)?)?;
        if bytes[at] == b'"' {
            return Some((at + 1, has_escapes));
        }
        has_escapes = true;
        at += 2;
    }
}

/// Where a map ends that is a [`Shape::Usual`] one.
fn usual_end(bytes: &[u8]) -> Option<usize> {
    if bytes.get(1) == Some(&b'}') {
        return Some(2);
    }
    let (mut at, mut last) = (1, None);
    loop {
        let plain = |start| match bytes.get(start)? {
            b'"' => text_end(bytes, start).filter(|(_, has_escapes)| !has_escapes),
            _ => None,
        };
        let (key_end, _) = plain(at)?;
        let key = &bytes[at + 1..key_end - 1];
        if bytes.get(key_end) != Some(&b':') || last.is_some_and(|last| last >= key) {
            return None;
        }
        last = Some(key);
        let (end, _) = plain(key_end + 1)?;
        match bytes.get(end)? {
            b',' => at = end + 1,
            b'}' => return Some(end + 1),
            _ => return None,
        }
    }
}

fn nested_end(bytes: &[u8]) -> Option<usize> {
    let (mut at, mut depth) = (0, 0_usize);
    loop {
        match bytes.get(at)? {
            b'"' => {
                at = text_end(bytes, at)?.0;
                continue;
            }
            b'{' | b'[' => depth += 1,
            b'}' | b']' => depth -= 1,
            _ => {}
        }
        at += 1;
        if depth == 0 {
            return Some(at);
        }
    }
}

fn number(text: &str) -> Result<Cell, String> {
    if let Ok(whole) = text.parse()
        && text != "-0"
    {
        return Ok(Cell::Integer(whole));
    }
    parsed(text).map(Cell::Real)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cells_keep_their_values() {
        let line = r#"[null,true,false,-3,18446744073709551615,0.5,-0,1e3,"","a","a\nb\/\u00e9",{},{"k":"v"},{"k":"v","l":""},{"k":"\n\/"},{"b":"1","a":"2","b":"3"},{"k":1},["x",1], [["]"],{"}":"{"}] , "é, ü" ]"#;
        let mut row = Row::default();
        row.bytes.extend(line.bytes());
        split(&mut row).unwrap();
        let expected = [
            ValueRef::Null,
            ValueRef::Integer(1),
            ValueRef::Integer(0),
            ValueRef::Integer(-3),
            ValueRef::Real(u64::MAX as f64),
            ValueRef::Real(0.5),
            ValueRef::Real(-0.),
            ValueRef::Real(1000.),
            ValueRef::Text(b""),
            ValueRef::Text(b"a"),
            ValueRef::Text("a\nb/\u{e9}".as_bytes()),
            ValueRef::Text(b"{}"),
            ValueRef::Text(br#"{"k":"v"}"#),
            ValueRef::Text(br#"{"k":"v","l":""}"#),
            ValueRef::Text(br#"{"k":"\n/"}"#),
            ValueRef::Text(br#"{"b":"3","a":"2"}"#),
            ValueRef::Text(br#"{"k":1}"#),
            ValueRef::Text(br#"["x",1]"#),
            ValueRef::Text(br#"[["]"],{"}":"{"}]"#),
            ValueRef::Text("é, ü".as_bytes()),
        ];
        let values: Vec<_> = (0..row.cells.len())
            .filter_map(|at| row.value(at))
            .collect();
        assert_eq!(values, expected);
        for broken in [
            "",
            "Code: 1",
            "[",
            "[]",
            "[1",
            "[1,",
            "[1 2]",
            "[1] x",
            "[nul]",
            "[1.]",
            r#"["a]"#,
            r#"["a"é]"#,
            r#"["\x"]"#,
            r#"[{"a":}]"#,
            r#"[{"a":[1}]"#,
            r#"["a"}"#,
            "{}",
        ] {
            row.clear();
            row.bytes.extend(broken.bytes());
            assert!(split(&mut row).is_err(), "{broken}");
        }
    }
}
