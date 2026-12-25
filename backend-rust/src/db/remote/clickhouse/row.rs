//! Rows to insert, in ClickHouse's `TabSeparated` format.

use std::{collections::BTreeMap, io::Write};

use opentelemetry_proto::tonic::trace::v1::ResourceSpans;
use prost::Message;
use rusqlite::{Result, types::Value};

use crate::db::remote::failure;

/// The column of a span as it arrived, which the other stores keep whole and this one in three parts.
const OTLP: &str = "otlp";
const OTLP_PARTS: [&str; 3] = ["resource_pb", "scope_pb", "span_pb"];

/// An `INSERT` of one row, taken apart.
pub struct Insert<'a> {
    pub table: &'a str,
    columns: Vec<&'a str>,
    values: Vec<Value>,
}

/// How a column takes the text it is given.
enum Kind {
    Text,
    /// A JSON object of texts, stored as a map.
    Map,
    /// A JSON list of texts, stored as an array.
    Array,
    /// 64 bits which the other stores can only hold signed.
    Unsigned,
}

impl Kind {
    fn of(table: &str, column: &str) -> Self {
        match column {
            "stack_hash" => Self::Unsigned,
            "stack" => Self::Array,
            "tags"
            | "dims"
            | "labels"
            | "resource_attributes"
            | "log_attributes"
            | "scope_attributes"
            | "span_attributes" => Self::Map,
            "attributes" if table == "sessions" => Self::Map,
            _ => Self::Text,
        }
    }
}

impl<'a> Insert<'a> {
    pub fn parse(sql: &'a str, mut values: Vec<Value>) -> Result<Self> {
        let parsed = sql
            .strip_prefix("INSERT OR REPLACE INTO ")
            .or_else(|| sql.strip_prefix("INSERT INTO "))
            .and_then(|rest| rest.split_once('('))
            .and_then(|(table, rest)| Some((table.trim(), rest.split_once(')')?.0)));
        let (table, columns) = parsed.ok_or_else(|| failure("not an insert of one row"))?;
        let mut columns: Vec<_> = columns.split(',').map(str::trim).collect();
        if columns.last() == Some(&OTLP) {
            columns.pop();
            let Some(Value::Blob(otlp)) = values.pop() else {
                return Err(failure("missing OTLP bytes"));
            };
            columns.extend(OTLP_PARTS);
            values.extend(otlp_parts(&otlp)?.map(Value::Blob));
        }
        if columns.len() != values.len() {
            return Err(failure(format!("bad column count for {table}")));
        }
        Ok(Self {
            table,
            columns,
            values,
        })
    }

    /// The statement that takes such rows.
    pub fn sql(&self) -> String {
        let columns = self.columns.join(",");
        format!("{}{columns}) FORMAT TabSeparated", start(self.table))
    }

    pub fn text(&self, column: &str) -> Option<&str> {
        let index = self.columns.iter().position(|name| *name == column)?;
        match &self.values[index] {
            Value::Text(text) => Some(text),
            _ => None,
        }
    }

    /// Adds the row to those of the same statement.
    pub fn write(&self, rows: &mut Vec<u8>) -> Result<()> {
        for (index, (column, value)) in self.columns.iter().zip(&self.values).enumerate() {
            if index > 0 {
                rows.push(b'\t');
            }
            write_value(rows, &Kind::of(self.table, column), value)?;
        }
        rows.push(b'\n');
        Ok(())
    }
}

/// What every insert into the table starts with.
pub fn start(table: &str) -> String {
    format!("INSERT INTO {table}(")
}

/// The resource, the scope and the span of a stored span.
fn otlp_parts(otlp: &[u8]) -> Result<[Vec<u8>; 3]> {
    let mut resource = ResourceSpans::decode(otlp).map_err(failure)?;
    let scope = resource.scope_spans.pop();
    let mut scope = scope.ok_or_else(|| failure("missing scope"))?;
    let span = scope.spans.pop().ok_or_else(|| failure("missing span"))?;
    Ok([
        resource.encode_to_vec(),
        scope.encode_to_vec(),
        span.encode_to_vec(),
    ])
}

fn write_value(row: &mut Vec<u8>, kind: &Kind, value: &Value) -> Result<()> {
    match (value, kind) {
        (Value::Null, _) => row.extend(b"\\N"),
        (Value::Integer(number), Kind::Unsigned) => {
            write!(row, "{}", *number as u64).map_err(failure)?;
        }
        (Value::Integer(number), _) => write!(row, "{number}").map_err(failure)?,
        (Value::Real(number), _) => write!(row, "{number}").map_err(failure)?,
        (Value::Blob(bytes), _) => escape(row, bytes),
        (Value::Text(json), Kind::Array) => {
            let texts: Vec<String> = serde_json::from_str(json).map_err(failure)?;
            write_list(row, b"[]", texts.iter(), |row, text| quote(row, text));
        }
        (Value::Text(json), Kind::Map) => {
            // Sorted, because a map in a sorting key is compared in the order it was written in.
            let map: BTreeMap<String, String> = serde_json::from_str(json).map_err(failure)?;
            write_list(row, b"{}", map.iter(), |row, (key, value)| {
                quote(row, key);
                row.push(b':');
                quote(row, value);
            });
        }
        (Value::Text(text), _) => escape(row, text.as_bytes()),
    }
    Ok(())
}

fn write_list<T>(
    row: &mut Vec<u8>,
    [open, close]: &[u8; 2],
    items: impl Iterator<Item = T>,
    write: impl Fn(&mut Vec<u8>, T),
) {
    row.push(*open);
    for (index, item) in items.enumerate() {
        if index > 0 {
            row.push(b',');
        }
        write(row, item);
    }
    row.push(*close);
}

fn quote(row: &mut Vec<u8>, text: &str) {
    row.push(b'\'');
    escape(row, text.as_bytes());
    row.push(b'\'');
}

pub fn escape(row: &mut Vec<u8>, bytes: &[u8]) {
    for &byte in bytes {
        match byte {
            0 => row.extend(b"\\0"),
            b'\t' => row.extend(b"\\t"),
            b'\n' => row.extend(b"\\n"),
            b'\r' => row.extend(b"\\r"),
            b'\\' | b'\'' => row.extend([b'\\', byte]),
            _ => row.push(byte),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn values_follow_their_columns() {
        let insert = Insert::parse(
            "INSERT OR REPLACE INTO sessions(id, attributes, stack, stack_hash, ended_at, note) VALUES(?,?,?,?,?,?)",
            vec![
                Value::Text("a\tb".into()),
                Value::Text(r#"{"z":"it's","a":"1"}"#.into()),
                Value::Text(r#"["x","y\n"]"#.into()),
                Value::Integer(-1),
                Value::Null,
                Value::Real(0.5),
            ],
        )
        .unwrap();
        assert_eq!(
            insert.sql(),
            "INSERT INTO sessions(id,attributes,stack,stack_hash,ended_at,note) FORMAT TabSeparated"
        );
        let mut rows = vec![];
        insert.write(&mut rows).unwrap();
        assert_eq!(
            String::from_utf8(rows).unwrap(),
            "a\\tb\t{'a':'1','z':'it\\'s'}\t['x','y\\n']\t18446744073709551615\t\\N\t0.5\n"
        );
    }

    #[test]
    fn an_insert_needs_a_value_for_each_column() {
        assert!(Insert::parse("INSERT INTO spans_v2(a,b) VALUES(?)", vec![Value::Null]).is_err());
        assert!(Insert::parse("UPDATE spans_v2 SET a=?", vec![Value::Null]).is_err());
    }
}
