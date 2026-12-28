//! Rows in ClickHouse's `Native` format: the values of each column behind each other, as the server keeps
//! them. Rows and texts it would first have to take apart, value by value.

use std::{
    borrow::Cow,
    collections::{BTreeMap, HashMap},
    fmt, mem,
};

use chrono::{DateTime, NaiveDate, NaiveDateTime, NaiveTime, Utc};
use rusqlite::{
    Result,
    types::{ToSqlOutput, ValueRef},
};
use serde::{
    Deserialize, Deserializer,
    de::{MapAccess, Visitor},
};
use serde_json::Value as Json;
use uuid::Uuid;

use crate::db::remote::{failure, statement::borrowed};

const NANOS: i128 = 1_000_000_000;
/// Go's zero time, which its driver stores as the epoch.
const UNSET: DateTime<Utc> =
    NaiveDateTime::new(NaiveDate::from_ymd_opt(1, 1, 1).unwrap(), NaiveTime::MIN).and_utc();

/// The columns of a table by name. Those of a type that no insert has are missing.
pub struct Types(HashMap<String, Type>);

#[derive(Clone)]
struct Type {
    name: String,
    column: Column,
}

impl Types {
    pub fn new<'a>(columns: impl Iterator<Item = (&'a str, &'a str)>) -> Self {
        let known = columns.filter_map(|(name, kind)| Some((name.to_owned(), Type::parse(kind)?)));
        Self(known.collect())
    }

    /// A block of rows with these columns, which has none yet.
    pub fn block(&self, columns: &[String]) -> Result<Block> {
        let columns = columns.iter().map(|name| {
            let known = self.0.get(name).cloned();
            let kind = known.ok_or_else(|| {
                failure(format!("ClickHouse has no column {name} to insert into"))
            })?;
            Ok((name.clone(), kind))
        });
        Ok(Block {
            columns: columns.collect::<Result<_>>()?,
            count: 0,
            is_broken: false,
        })
    }
}

/// Rows for one insert, whose values go to their columns at once.
pub struct Block {
    columns: Vec<(String, Type)>,
    pub count: usize,
    /// Whether a row did not fit, which leaves some columns with one value more than the others.
    is_broken: bool,
}

impl Block {
    /// Adds a row. A value that is missing where the table takes none gets the column's default.
    pub fn add(&mut self, row: &[ToSqlOutput]) -> Result<()> {
        let pushed = self.push(row);
        self.is_broken |= pushed.is_err();
        pushed
    }

    fn push(&mut self, row: &[ToSqlOutput]) -> Result<()> {
        for ((name, kind), value) in self.columns.iter_mut().zip(row) {
            let value = borrowed(value)?;
            if value == ValueRef::Null {
                kind.allow_nulls(self.count);
            }
            let pushed = kind.column.push(value);
            pushed.map_err(|e| failure(format!("column {name}: {e}")))?;
        }
        self.count += 1;
        Ok(())
    }

    pub fn encode(&self) -> Result<Vec<u8>> {
        if self.is_broken {
            return Err(failure("a row did not fit its table"));
        }
        let mut out = vec![];
        write_length(&mut out, self.columns.len());
        write_length(&mut out, self.count);
        for (name, kind) in &self.columns {
            write_text(&mut out, name.as_bytes());
            write_text(&mut out, kind.name.as_bytes());
            kind.column.write_prefix(&mut out);
            kind.column.write(&mut out);
        }
        Ok(out)
    }
}

impl Type {
    fn parse(name: &str) -> Option<Self> {
        let (base, arguments) = match name.strip_suffix(')').and_then(|n| n.split_once('(')) {
            Some((base, arguments)) => (base, split(arguments)),
            None => (name, vec![]),
        };
        let inner = |index: usize| Some(Self::parse(arguments.get(index)?)?.column);
        let column = match base {
            "String" => Plain::Text.into(),
            "UUID" => Plain::Uuid.into(),
            "Bool" | "Int8" | "UInt8" => Plain::Integer(1).into(),
            "Int16" | "UInt16" => Plain::Integer(2).into(),
            "Int32" | "UInt32" => Plain::Integer(4).into(),
            "Int64" | "UInt64" => Plain::Integer(8).into(),
            "Float32" => Plain::Float32.into(),
            "Float64" => Plain::Float64.into(),
            "DateTime" => Plain::DateTime.into(),
            "DateTime64" => {
                let digits: u32 = arguments.first()?.parse().ok()?;
                Plain::DateTime64(10_i64.pow(9_u32.checked_sub(digits)?)).into()
            }
            "LowCardinality" if arguments == ["String"] => {
                Column::Dictionary(Dictionary::default())
            }
            "Nullable" => match inner(0)? {
                Column::Plain(kind, _) => Column::Nullable(vec![], kind, vec![]),
                _ => return None,
            },
            "Array" => Column::Array(vec![], inner(0)?.into()),
            "Map" if arguments == ["LowCardinality(String)", "String"] => {
                Column::Map(Maps::default())
            }
            "Tuple" => Column::Tuple((0..arguments.len()).map(inner).collect::<Option<_>>()?),
            "SimpleAggregateFunction" => return Self::parse(arguments.get(1)?),
            _ => return None,
        };
        Some(Self {
            name: name.into(),
            column,
        })
    }

    /// The server takes a null for a value that is missing, and puts the column's default there. The
    /// column has `count` values already.
    fn allow_nulls(&mut self, count: usize) {
        let (name, kind, data) = match &mut self.column {
            Column::Plain(kind, data) => (mem::take(&mut self.name), *kind, mem::take(data)),
            Column::Dictionary(dictionary) => ("String".into(), Plain::Text, dictionary.plain()),
            _ => return,
        };
        self.name = format!("Nullable({name})");
        self.column = Column::Nullable(vec![0; count], kind, data);
    }
}

/// The arguments of a type, at the commas outside of parentheses.
fn split(arguments: &str) -> Vec<&str> {
    let mut depth = 0;
    let parts = arguments.split(|c| {
        depth += i32::from(c == '(') - i32::from(c == ')');
        c == ',' && depth == 0
    });
    parts.map(str::trim).collect()
}

/// The values of a column. Lists keep where each of them ends among their items.
#[derive(Clone)]
enum Column {
    Plain(Plain, Vec<u8>),
    Dictionary(Dictionary),
    Nullable(Vec<u8>, Plain, Vec<u8>),
    Array(Vec<u64>, Box<Column>),
    Map(Maps),
    Tuple(Vec<Column>),
}

/// A text of a JSON object, borrowed unless it has escapes.
#[derive(Deserialize, PartialEq, Eq, PartialOrd, Ord)]
struct Text<'a>(#[serde(borrow)] Cow<'a, str>);

impl Column {
    /// Adds a value. Lists, tuples and maps come as JSON.
    fn push(&mut self, value: ValueRef) -> Result<()> {
        match self {
            Self::Plain(kind, data) => kind.write(data, value)?,
            Self::Dictionary(dictionary) => dictionary.push(&text(value)),
            Self::Nullable(nulls, kind, data) => {
                let is_null = value == ValueRef::Null;
                nulls.push(is_null.into());
                if is_null {
                    data.resize(data.len() + kind.size(), 0);
                } else {
                    kind.write(data, value)?;
                }
            }
            Self::Map(maps) => maps.push(&text(value))?,
            Self::Array(..) | Self::Tuple(_) => {
                let json = match value {
                    ValueRef::Null => Json::Array(vec![]),
                    _ => serde_json::from_slice(&text(value)).map_err(failure)?,
                };
                self.push_json(&json)?;
            }
        }
        Ok(())
    }

    fn push_json(&mut self, json: &Json) -> Result<()> {
        match (self, json) {
            (Self::Array(ends, items), Json::Array(list)) => {
                add_end(ends, list.len());
                list.iter().try_for_each(|item| items.push_json(item))
            }
            (Self::Tuple(columns), Json::Array(list)) if columns.len() == list.len() => {
                let mut pairs = columns.iter_mut().zip(list);
                pairs.try_for_each(|(column, item)| column.push_json(item))
            }
            (column, Json::String(text)) => column.push(ValueRef::Text(text.as_bytes())),
            (column, Json::Number(number)) => column.push(match number.as_i64() {
                Some(whole) => ValueRef::Integer(whole),
                None => ValueRef::Real(number.as_f64().unwrap_or(f64::NAN)),
            }),
            _ => Err(failure("a list has something else in it than its column")),
        }
    }

    /// What the server reads before all values of the column, those of nested columns included.
    fn write_prefix(&self, out: &mut Vec<u8>) {
        match self {
            Self::Plain(..) | Self::Nullable(..) => {}
            Self::Dictionary(_) | Self::Map(_) => out.extend(Dictionary::VERSION.to_le_bytes()),
            Self::Array(_, items) => items.write_prefix(out),
            Self::Tuple(columns) => columns.iter().for_each(|c| c.write_prefix(out)),
        }
    }

    fn write(&self, out: &mut Vec<u8>) {
        match self {
            Self::Plain(_, data) => out.extend(data),
            Self::Dictionary(dictionary) => dictionary.write(out),
            Self::Nullable(nulls, _, data) => {
                out.extend(nulls);
                out.extend(data);
            }
            Self::Array(ends, items) => {
                out.extend(ends.iter().flat_map(|end| end.to_le_bytes()));
                items.write(out);
            }
            Self::Map(maps) => maps.write(out),
            Self::Tuple(columns) => columns.iter().for_each(|column| column.write(out)),
        }
    }
}

fn add_end(ends: &mut Vec<u64>, items: usize) {
    ends.push(ends.last().unwrap_or(&0) + items as u64);
}

/// Maps from text to text. The attributes of a resource come with every one of its rows, so a map that
/// is the same as the one before is copied.
#[derive(Clone, Default)]
struct Maps {
    ends: Vec<u64>,
    keys: Dictionary,
    values: Vec<u8>,
    /// The last map as JSON, and where its keys and values start.
    last: Vec<u8>,
    last_starts: (usize, usize),
}

impl Maps {
    fn push(&mut self, json: &[u8]) -> Result<()> {
        let json = if json.is_empty() { b"{}" } else { json };
        let starts = (self.keys.values.len(), self.values.len());
        if self.last == json {
            let (keys, values) = self.last_starts;
            self.keys.values.extend_from_within(keys..);
            self.values.extend_from_within(values..);
        } else {
            self.read(json).map_err(failure)?;
            self.last.clear();
            self.last.extend(json);
        }
        self.last_starts = starts;
        self.ends.push(self.keys.values.len() as u64);
        Ok(())
    }

    /// Its keys have to be sorted, because a map in a sorting key is compared in the order it was written
    /// in. Ingest writes them so; other maps are sorted first.
    fn read(&mut self, json: &[u8]) -> serde_json::Result<()> {
        let mut reader = serde_json::Deserializer::from_slice(json);
        let (keys, values) = (self.keys.values.len(), self.values.len());
        if reader.deserialize_map(SortedMap(self))? {
            return reader.end();
        }
        self.keys.values.truncate(keys);
        self.values.truncate(values);
        let map: BTreeMap<Text, Text> = serde_json::from_slice(json)?;
        for (key, value) in &map {
            self.add(key, value);
        }
        Ok(())
    }

    fn add(&mut self, key: &Text, value: &Text) {
        self.keys.push(key.0.as_bytes());
        write_text(&mut self.values, value.0.as_bytes());
    }

    fn write(&self, out: &mut Vec<u8>) {
        out.extend(self.ends.iter().flat_map(|end| end.to_le_bytes()));
        self.keys.write(out);
        out.extend(&self.values);
    }
}

/// Adds the entries of a map as they are read, and tells whether each key was behind the one before.
struct SortedMap<'a>(&'a mut Maps);

impl<'de> Visitor<'de> for SortedMap<'_> {
    type Value = bool;

    fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str("a map of texts")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<bool, A::Error> {
        let mut last: Option<Text> = None;
        let mut is_sorted = true;
        while let Some((key, value)) = map.next_entry::<Text, Text>()? {
            is_sorted &= last.as_ref().is_none_or(|last| *last < key);
            if is_sorted {
                self.0.add(&key, &value);
            }
            last = Some(key);
        }
        Ok(is_sorted)
    }
}

/// Texts of which many are the same: each different one once, and the place of every value among them.
#[derive(Clone, Default)]
struct Dictionary {
    places: HashMap<Vec<u8>, u32>,
    texts: Vec<u8>,
    values: Vec<u32>,
}

impl Dictionary {
    /// Of the format, as is `FLAGS`: the block brings its own texts, and has no others.
    const VERSION: u64 = 1;
    const FLAGS: u64 = 1 << 9 | 1 << 10;

    fn push(&mut self, text: &[u8]) {
        let next = self.places.len() as u32;
        let place = self.places.get(text).copied().unwrap_or_else(|| {
            self.places.insert(text.into(), next);
            write_text(&mut self.texts, text);
            next
        });
        self.values.push(place);
    }

    /// All values as a column of plain texts.
    fn plain(&self) -> Vec<u8> {
        let mut texts = vec![&[][..]; self.places.len()];
        for (text, place) in &self.places {
            texts[*place as usize] = text;
        }
        let mut data = vec![];
        for place in &self.values {
            write_text(&mut data, texts[*place as usize]);
        }
        data
    }

    fn write(&self, out: &mut Vec<u8>) {
        if self.values.is_empty() {
            return;
        }
        let (width, size) = match self.places.len() {
            0..=0x100 => (0, 1),
            0x101..=0x1_0000 => (1, 2),
            _ => (2, 4),
        };
        out.extend((Self::FLAGS | width).to_le_bytes());
        out.extend((self.places.len() as u64).to_le_bytes());
        out.extend(&self.texts);
        out.extend((self.values.len() as u64).to_le_bytes());
        for place in &self.values {
            out.extend(&place.to_le_bytes()[..size]);
        }
    }
}

/// A type whose values stand on their own.
#[derive(Clone, Copy)]
enum Plain {
    Text,
    Uuid,
    /// The bytes it takes.
    Integer(usize),
    Float32,
    Float64,
    DateTime,
    /// The nanoseconds in the smallest step it keeps.
    DateTime64(i64),
}

impl From<Plain> for Column {
    fn from(kind: Plain) -> Self {
        Self::Plain(kind, vec![])
    }
}

impl Plain {
    /// The bytes of the empty value, all of them zero.
    fn size(self) -> usize {
        match self {
            Self::Text => 1,
            Self::Uuid => 16,
            Self::Integer(size) => size,
            Self::Float32 | Self::DateTime => 4,
            Self::Float64 | Self::DateTime64(_) => 8,
        }
    }

    fn write(self, out: &mut Vec<u8>, value: ValueRef) -> Result<()> {
        match self {
            Self::Text => write_text(out, &text(value)),
            Self::Uuid => {
                let (high, low) = Uuid::try_parse_ascii(&text(value))
                    .map_err(failure)?
                    .as_u64_pair();
                out.extend(high.to_le_bytes());
                out.extend(low.to_le_bytes());
            }
            Self::Integer(size) => out.extend(&integer(value)?.to_le_bytes()[..size]),
            Self::Float32 => out.extend((float(value)? as f32).to_le_bytes()),
            Self::Float64 => out.extend(float(value)?.to_le_bytes()),
            Self::DateTime => {
                let at = time(&text(value))?;
                let seconds = if at == UNSET { 0 } else { at.timestamp() };
                out.extend((seconds as u32).to_le_bytes());
            }
            Self::DateTime64(step) => {
                let at = time(&text(value))?;
                let nanos = i128::from(at.timestamp()) * NANOS;
                let nanos = nanos + i128::from(at.timestamp_subsec_nanos());
                // Go counts in 64 bits, where a time that is too far away becomes another one.
                let nanos = if at == UNSET { 0 } else { nanos as i64 };
                out.extend((nanos / step).to_le_bytes());
            }
        }
        Ok(())
    }
}

fn text(value: ValueRef<'_>) -> Cow<'_, [u8]> {
    match value {
        ValueRef::Null => Cow::default(),
        ValueRef::Integer(number) => number.to_string().into_bytes().into(),
        ValueRef::Real(number) => number.to_string().into_bytes().into(),
        ValueRef::Text(bytes) | ValueRef::Blob(bytes) => bytes.into(),
    }
}

/// Wide enough for 64 bits with and without a sign, which the server tells apart.
fn integer(value: ValueRef) -> Result<i128> {
    match value {
        ValueRef::Integer(number) => Ok(number.into()),
        ValueRef::Real(number) if number.fract() == 0. => Ok(number as i128),
        _ => String::from_utf8_lossy(&text(value))
            .parse()
            .map_err(failure),
    }
}

fn float(value: ValueRef) -> Result<f64> {
    match value {
        ValueRef::Integer(number) => Ok(number as f64),
        ValueRef::Real(number) => Ok(number),
        _ => String::from_utf8_lossy(&text(value))
            .parse()
            .map_err(failure),
    }
}

/// A time as the repositories write it, in UTC unless it says otherwise.
fn time(text: &[u8]) -> Result<DateTime<Utc>> {
    let text = String::from_utf8_lossy(text);
    DateTime::parse_from_rfc3339(&text)
        .map(|time| time.to_utc())
        .or_else(|_| {
            NaiveDateTime::parse_from_str(&text, "%Y-%m-%d %H:%M:%S%.f").map(|t| t.and_utc())
        })
        .map_err(|e| failure(format!("{text:?} is no time: {e}")))
}

/// Seven bits to a byte, the lowest first.
fn write_length(out: &mut Vec<u8>, mut length: usize) {
    while length >= 0x80 {
        out.push(length as u8 | 0x80);
        length >>= 7;
    }
    out.push(length as u8);
}

fn write_text(out: &mut Vec<u8>, text: &[u8]) {
    write_length(out, text.len());
    out.extend(text);
}

#[cfg(test)]
mod tests {
    use rusqlite::types::Value;

    use super::*;

    fn text(text: &str) -> Value {
        Value::Text(text.into())
    }

    /// The bytes of a column after its name and type, and the type it was sent as.
    fn column(kind: &str, values: Vec<Value>) -> (String, Vec<u8>) {
        let types = Types::new([("c", kind)].into_iter());
        let mut block = types.block(&["c".into()]).unwrap();
        let count = values.len() as u8;
        for value in &values {
            block.add(&[value.into()]).unwrap();
        }
        let block = block.encode().unwrap();
        assert_eq!(block[..4], [1, count, 1, b'c']);
        let end = 5 + usize::from(block[4]);
        let sent = String::from_utf8(block[5..end].into()).unwrap();
        (sent, block[end..].into())
    }

    fn words(words: &[u64]) -> Vec<u8> {
        words.iter().flat_map(|word| word.to_le_bytes()).collect()
    }

    #[test]
    fn numbers_take_the_bytes_of_their_type() {
        let (_, bytes) = column("Int16", vec![Value::Integer(-2), text("258")]);
        assert_eq!(bytes, [0xfe, 0xff, 2, 1]);
        let (_, bytes) = column(
            "UInt64",
            vec![Value::Integer(-1), text("18446744073709551615")],
        );
        assert_eq!(bytes, [0xff; 16]);
        let (_, bytes) = column("Float64", vec![Value::Real(0.5), Value::Integer(2)]);
        assert_eq!(bytes, words(&[0.5_f64.to_bits(), 2_f64.to_bits()]));
        let (sent, bytes) = column(
            "SimpleAggregateFunction(max, Float64)",
            vec![Value::Real(1.)],
        );
        assert_eq!(
            (sent.as_str(), bytes),
            ("Float64", words(&[1_f64.to_bits()]))
        );
    }

    #[test]
    fn times_are_cut_to_what_the_column_keeps() {
        let at = "2026-03-01T19:00:01.123456789Z";
        let seconds = 1_772_391_601_u64;
        let (_, bytes) = column("DateTime64(9, 'UTC')", vec![text(at)]);
        assert_eq!(bytes, words(&[seconds * 1_000_000_000 + 123_456_789]));
        let (_, bytes) = column(
            "DateTime64(3)",
            vec![
                text(at),
                text("2026-03-01 19:00:01"),
                text("0001-01-01T00:00:00Z"),
            ],
        );
        assert_eq!(bytes, words(&[seconds * 1000 + 123, seconds * 1000, 0]));
        let (_, bytes) = column("DateTime", vec![text(at), text("0001-01-01T00:00:00Z")]);
        assert_eq!(bytes, words(&[seconds]));
    }

    #[test]
    fn different_texts_are_sent_once() {
        let (_, bytes) = column(
            "LowCardinality(String)",
            vec![text("a"), text("b"), text("a")],
        );
        let mut expected = words(&[1, 1 << 9 | 1 << 10, 2]);
        expected.extend([1, b'a', 1, b'b']);
        expected.extend(words(&[3]));
        expected.extend([0, 1, 0]);
        assert_eq!(bytes, expected);

        let many = (0..300).map(|i| Value::Text(i.to_string()));
        let mut dictionary = Dictionary::default();
        many.for_each(|value| dictionary.push(&super::text((&value).into())));
        let mut out = vec![];
        dictionary.write(&mut out);
        assert_eq!(out[0], 1, "places above 255 need two bytes");
        assert_eq!(out[out.len() - 2..], 299_u16.to_le_bytes());
    }

    #[test]
    fn maps_are_sorted_by_key() {
        let (_, bytes) = column(
            "Map(LowCardinality(String), String)",
            vec![text(r#"{"z":"it's\n","a":""}"#), text("{}")],
        );
        let mut expected = words(&[1, 2, 2, 1 << 9 | 1 << 10, 2]);
        // The dictionary has the keys as they were met, the map has them sorted.
        expected.extend([1, b'z', 1, b'a']);
        expected.extend(words(&[2]));
        expected.extend([1, 0]);
        expected.extend(b"\0\x05it's\n");
        assert_eq!(bytes, expected);
        let (_, bytes) = column("Map(LowCardinality(String), String)", vec![text("{}")]);
        assert_eq!(
            bytes,
            words(&[1, 0]),
            "a dictionary without values is left out"
        );
    }

    #[test]
    fn a_map_can_come_again() {
        let kind = "Map(LowCardinality(String), String)";
        let (once, again) = (r#"{"a":"1","b":"2"}"#, r#"{"b":"2","a":"1"}"#);
        let (_, copied) = column(
            kind,
            vec![text(once), text(once), text("{}"), Value::Null, text(once)],
        );
        let (_, read) = column(
            kind,
            vec![
                text(once),
                text(again),
                Value::Null,
                text("{}"),
                text(again),
            ],
        );
        assert_eq!(copied, read);
        assert_eq!(copied[8..48], words(&[2, 4, 4, 4, 6]));
    }

    #[test]
    fn a_key_that_comes_twice_has_its_last_value() {
        let kind = "Map(LowCardinality(String), String)";
        let (_, twice) = column(kind, vec![text(r#"{"a":"1","a":"2"}"#)]);
        let (_, once) = column(kind, vec![text(r#"{"a":"2"}"#)]);
        assert_eq!(twice, once);
    }

    #[test]
    fn lists_say_where_they_end() {
        let (_, bytes) = column(
            "SimpleAggregateFunction(sumMap, Tuple(Array(Int32), Array(Float64)))",
            vec![text("[[3],[0.5]]"), text("[[],[]]"), text("[[4],[1]]")],
        );
        let mut expected = words(&[1, 1, 2]);
        expected.extend([3, 0, 0, 0, 4, 0, 0, 0]);
        expected.extend(words(&[1, 1, 2, 0.5_f64.to_bits(), 1_f64.to_bits()]));
        assert_eq!(bytes, expected);
    }

    #[test]
    fn a_missing_value_leaves_the_default_to_the_server() {
        let id = "5b8e1a2f-3c4d-4e5f-8a9b-0c1d2e3f4a5b";
        let (sent, bytes) = column("Nullable(UUID)", vec![Value::Null, text(id)]);
        let mut expected = vec![1, 0];
        expected.extend(words(&[0, 0, 0x5b8e_1a2f_3c4d_4e5f, 0x8a9b_0c1d_2e3f_4a5b]));
        assert_eq!((sent.as_str(), bytes), ("Nullable(UUID)", expected));
        let (sent, bytes) = column("LowCardinality(String)", vec![text("a"), Value::Null]);
        assert_eq!(
            (sent.as_str(), &bytes[..]),
            ("Nullable(String)", &[0, 1, 1, b'a', 0][..])
        );
        let (sent, bytes) = column("Int16", vec![Value::Integer(7), Value::Null]);
        assert_eq!(
            (sent.as_str(), &bytes[..]),
            ("Nullable(Int16)", &[0, 1, 7, 0, 0, 0][..])
        );
    }

    #[test]
    fn what_does_not_fit_is_refused() {
        let types = Types::new(
            [
                ("id", "UUID"),
                ("at", "DateTime64(3)"),
                ("state", "AggregateFunction(max, Float64)"),
            ]
            .into_iter(),
        );
        for name in ["state", "other"] {
            let refused = types.block(&[name.into()]).err().unwrap();
            assert!(refused.to_string().contains(name), "{name}");
        }
        for (name, value, valid) in [
            ("id", "x", "5b8e1a2f-3c4d-4e5f-8a9b-0c1d2e3f4a5b"),
            ("at", "soon", "2026-03-01T19:00:01Z"),
        ] {
            let mut block = types.block(&[name.into()]).unwrap();
            let refused = block.add(&[value.into()]).unwrap_err();
            assert!(refused.to_string().contains(name), "{name}");
            block.add(&[valid.into()]).unwrap();
            assert!(block.encode().is_err(), "{name}: other rows are not sent");
        }
    }
}
