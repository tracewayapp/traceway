//! Reads, whose rows are decoded one at a time.

use std::{
    fmt,
    io::{BufRead, BufReader, Read},
    sync::Arc,
};

use base64::{Engine, engine::general_purpose::STANDARD};
use opentelemetry_proto::tonic::trace::v1::{ResourceSpans, ScopeSpans, Span};
use prost::Message;
use rusqlite::{Result, types::Value};
use serde::{
    Deserialize, Deserializer,
    de::{
        MapAccess, SeqAccess, Visitor,
        value::{MapAccessDeserializer, SeqAccessDeserializer},
    },
};

use super::{Answer, Rows, Store, bind::bind, decoded, exception::unavailable, slots::Slot};
use crate::db::remote::{failure, statement::Row};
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
            rows.push(row);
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
            source: BufReader::with_capacity(BUFFER, decoded(response)),
            line: vec![],
            names: Arc::default(),
            is_otlp,
        };
        if !stream.next_line()? {
            return Err(failure("missing column names"));
        }
        stream.names = Arc::new(serde_json::from_slice(&stream.line).map_err(failure)?);
        Ok(stream)
    }
}

pub struct Stream {
    _slot: Slot,
    source: BufReader<Box<dyn Read + Send>>,
    line: Vec<u8>,
    names: Arc<Vec<String>>,
    is_otlp: bool,
}

impl Stream {
    fn next_line(&mut self) -> Result<bool> {
        self.line.clear();
        self.source
            .read_until(b'\n', &mut self.line)
            .map_err(unavailable)?;
        Ok(!self.line.is_empty())
    }

    pub fn next(&mut self) -> Result<Option<Row>> {
        if !self.next_line()? {
            return Ok(None);
        }
        let cells: Vec<Cell> = match serde_json::from_slice(&self.line) {
            Ok(cells) => cells,
            Err(error) => {
                // ClickHouse >= 25 writes raw exception text mid-stream after the response buffer flushes.
                let mut text = String::from_utf8_lossy(&self.line).into_owned();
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
        };
        // ClickHouse < 25 appends a mid-stream exception as a single-element JSON array.
        if cells.len() == 1
            && let Value::Text(text) = &cells[0].0
            && text.starts_with("Code: ")
            && text.contains(". DB::")
            && (self.names.len() != 1 || text.contains("(version "))
        {
            return Err(super::exception::exception(None, 500, text));
        }
        let mut values: Vec<_> = cells.into_iter().map(|cell| cell.0).collect();
        if self.is_otlp {
            values = vec![Value::Blob(otlp(&values)?)];
        }
        Ok(Some(Row::new(self.names.clone(), values)))
    }
}

/// A stored span, put together again.
fn otlp(parts: &[Value]) -> Result<Vec<u8>> {
    let [Value::Text(resource), Value::Text(scope), Value::Text(span)] = parts else {
        return Err(failure("invalid OTLP columns"));
    };
    let mut resource: ResourceSpans = message(resource)?;
    let mut scope: ScopeSpans = message(scope)?;
    let span: Span = message(span)?;
    scope.spans.push(span);
    resource.scope_spans.push(scope);
    Ok(resource.encode_to_vec())
}

fn message<M: Message + Default>(base64: &str) -> Result<M> {
    let bytes = STANDARD.decode(base64).map_err(failure)?;
    M::decode(&*bytes).map_err(failure)
}

/// One value of a row, read without building a JSON tree of the result.
struct Cell(Value);

impl<'de> Deserialize<'de> for Cell {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        deserializer.deserialize_any(CellVisitor)
    }
}

struct CellVisitor;

impl<'de> Visitor<'de> for CellVisitor {
    type Value = Cell;

    fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str("a value")
    }

    fn visit_unit<E>(self) -> Result<Cell, E> {
        Ok(Cell(Value::Null))
    }

    fn visit_bool<E>(self, value: bool) -> Result<Cell, E> {
        Ok(Cell(Value::Integer(value.into())))
    }

    fn visit_i64<E>(self, value: i64) -> Result<Cell, E> {
        Ok(Cell(Value::Integer(value)))
    }

    fn visit_u64<E>(self, value: u64) -> Result<Cell, E> {
        let value = i64::try_from(value).map_or(Value::Real(value as f64), Value::Integer);
        Ok(Cell(value))
    }

    fn visit_f64<E>(self, value: f64) -> Result<Cell, E> {
        Ok(Cell(Value::Real(value)))
    }

    fn visit_str<E>(self, value: &str) -> Result<Cell, E> {
        Ok(Cell(Value::Text(value.into())))
    }

    fn visit_string<E>(self, value: String) -> Result<Cell, E> {
        Ok(Cell(Value::Text(value)))
    }

    fn visit_seq<A: SeqAccess<'de>>(self, seq: A) -> Result<Cell, A::Error> {
        json(SeqAccessDeserializer::new(seq))
    }

    fn visit_map<A: MapAccess<'de>>(self, map: A) -> Result<Cell, A::Error> {
        json(MapAccessDeserializer::new(map))
    }
}

/// A map or an array, as the JSON text the other stores hold for it.
fn json<'de, D: Deserializer<'de>>(deserializer: D) -> Result<Cell, D::Error> {
    let value = serde_json::Value::deserialize(deserializer)?;
    Ok(Cell(Value::Text(value.to_string())))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cells_keep_their_values() {
        let row = r#"[null,true,-3,18446744073709551615,0.5,"a\nb",{"k":"v"},["x",1]]"#;
        let cells: Vec<Cell> = serde_json::from_str(row).unwrap();
        let text = |text: &str| Value::Text(text.into());
        let expected = [
            Value::Null,
            Value::Integer(1),
            Value::Integer(-3),
            Value::Real(u64::MAX as f64),
            Value::Real(0.5),
            text("a\nb"),
            text(r#"{"k":"v"}"#),
            text(r#"["x",1]"#),
        ];
        assert!(cells.into_iter().map(|cell| cell.0).eq(expected));
    }
}
