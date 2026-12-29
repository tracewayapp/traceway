//! Reads, whose rows are decoded one at a time.

use std::io::{BufRead, BufReader, Read};

use base64::{Engine, engine::general_purpose::STANDARD};
use opentelemetry_proto::tonic::trace::v1::{ResourceSpans, ScopeSpans, Span};
use prost::Message;
use rusqlite::{
    Result,
    types::{Value, ValueRef},
};
use serde_json::{Value as Json, value::RawValue};

use super::{Answer, Answered, Rows, Store, bind::bind, exception::unavailable, slots::Slot};
use crate::db::remote::{
    failure,
    statement::{Cell, Row},
};
use crate::scope;

const BUFFER: usize = 64 << 10;
/// The columns that make up the `otlp` of the other stores, see `row::Insert`.
const OTLP_COLUMNS: &str =
    "SELECT base64Encode(resource_pb),base64Encode(scope_pb),base64Encode(span_pb)";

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
        let sql = sql
            .replace("SELECT otlp FROM", &format!("{OTLP_COLUMNS} FROM"))
            .replace("otlp DESC", "span_version DESC")
            .replace("instr(", "position(");
        let is_otlp = sql.starts_with(OTLP_COLUMNS);
        let (sql, mut params) = bind(&sql, args)?;
        if let Some(seconds) = seconds {
            params.push(("max_execution_time".into(), seconds.to_string()));
        }
        let sql = format!("{sql} FORMAT JSONCompactEachRowWithNames");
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
fn split(row: &mut Row) -> serde_json::Result<()> {
    let line = &row.bytes;
    let values: Vec<&RawValue> = serde_json::from_slice(line)?;
    // Texts that differ from how they were sent go behind the line.
    let mut more = String::new();
    let mut add = |text: &str| {
        let start = line.len() + more.len();
        more.push_str(text);
        Cell::Text(start..start + text.len())
    };
    for value in values {
        let value = value.get();
        let start = value.as_ptr().addr() - line.as_ptr().addr();
        let end = start + value.len();
        let has_escapes = || memchr::memchr(b'\\', value.as_bytes()).is_some();
        row.cells.push(match value.as_bytes()[0] {
            b'n' => Cell::Null,
            b't' => Cell::Integer(1),
            b'f' => Cell::Integer(0),
            b'"' if !has_escapes() => Cell::Text(start + 1..end - 1),
            b'"' => add(&serde_json::from_str::<String>(value)?),
            b'{' if !has_escapes() && is_usual(value) => Cell::Text(start..end),
            b'{' | b'[' => add(&serde_json::from_str::<Json>(value)?.to_string()),
            _ => number(value)?,
        });
    }
    row.bytes.extend_from_slice(more.as_bytes());
    Ok(())
}

/// Whether a map without escapes holds only texts and each key once, which is sure when they are sorted.
/// Reading it as JSON and writing it again would then not change it.
fn is_usual(map: &str) -> bool {
    let mut parts = map.split('"');
    if parts.next() != Some("{") {
        return map == "{}";
    }
    let mut last = None;
    loop {
        let entry = [(); 4].map(|()| parts.next());
        let [Some(key), Some(":"), Some(_), Some(end)] = entry else {
            return false;
        };
        if last.is_some_and(|last| last >= key) {
            return false;
        }
        last = Some(key);
        match end {
            "," => {}
            "}" => return true,
            _ => return false,
        }
    }
}

fn number(text: &str) -> serde_json::Result<Cell> {
    if let Ok(whole) = text.parse()
        && text != "-0"
    {
        return Ok(Cell::Integer(whole));
    }
    serde_json::from_str(text).map(Cell::Real)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cells_keep_their_values() {
        let line = r#"[null,true,false,-3,18446744073709551615,0.5,-0,1e3,"","a","a\nb\/\u00e9",{},{"k":"v"},{"k":"v","l":""},{"k":"\n\/"},{"b":"1","a":"2","b":"3"},{"k":1},["x",1]]"#;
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
        ];
        let values: Vec<_> = (0..row.cells.len())
            .filter_map(|at| row.value(at))
            .collect();
        assert_eq!(values, expected);
        for broken in ["", "Code: 1", "[", "[1", "[1] x", r#"["\x"]"#, "{}"] {
            row.clear();
            row.bytes.extend(broken.bytes());
            assert!(split(&mut row).is_err(), "{broken}");
        }
    }
}
