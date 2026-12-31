//! Rows in ClickHouse's `Native` format: the values of each column behind each other, as the server keeps
//! them. Rows and texts it would first have to take apart, value by value.

use std::{
    borrow::Cow,
    collections::{BTreeMap, HashMap},
    fmt,
    hash::BuildHasher,
    mem,
    ops::Range,
};

use chrono::{DateTime, NaiveDate, NaiveDateTime, NaiveTime, Utc};
use hashbrown::{DefaultHashBuilder, HashTable};
use rusqlite::{Result, types::ValueRef};
use serde::{
    Deserialize, Deserializer,
    de::{MapAccess, Visitor},
};
use serde_json::Value as Json;
use uuid::Uuid;

use super::packed::{Blocks, Packer};
use crate::db::{
    remote::failure,
    telemetry::{Common, Field, Map},
};
use crate::time::stamp;

const NANOS: i64 = 1_000_000_000;
/// After its first row a block has room for so many, and grows by the same factor whenever it is full:
/// even a small upload has dozens of lists that would each be moved with every doubling.
const GROWTH: usize = 16;
/// A list never gets more room than this at a time that it might not need.
const MAX_ROOM: usize = 1 << 20;
/// Of how many lists of names a column of maps remembers where they are.
const MOST_NAMES: usize = 16;
/// Go's zero time, which its driver stores as the epoch.
const UNSET: DateTime<Utc> =
    NaiveDateTime::new(NaiveDate::from_ymd_opt(1, 1, 1).unwrap(), NaiveTime::MIN).and_utc();

/// The columns of a table by name. Those of a type that no insert has are missing.
pub struct Types(HashMap<String, Type>);

#[derive(Clone)]
struct Type {
    name: String,
    column: Column,
    /// Whether it is another one than that of the table, for the nulls in it.
    is_changed: bool,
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
            room: 1,
            group: None,
            is_broken: false,
        })
    }
}

/// Rows for one insert, whose values go to their columns at once.
#[derive(Default)]
pub struct Block {
    columns: Vec<(String, Type)>,
    pub count: usize,
    /// The rows it has room for.
    room: usize,
    group: Option<Group>,
    /// Whether a row did not fit, which leaves some columns with one value more than the others.
    is_broken: bool,
}

/// The last rows, when they have their first values in common: those are in the columns only once.
struct Group {
    /// Of the [`Common`] they have.
    id: u64,
    /// The rows before it.
    before: usize,
    /// Where the values are, column by column.
    starts: Vec<Start>,
}

impl Block {
    /// Adds a row, whose first values are those of `common`. A value that is missing where the table
    /// takes none gets the column's default.
    pub fn add<'r, 'a: 'r>(
        &mut self,
        common: Option<&Common>,
        own: impl IntoIterator<Item = &'r Field<'a>>,
    ) -> Result<()> {
        let pushed = self
            .group(common)
            .and_then(|common| self.push(common, own.into_iter()));
        self.is_broken |= pushed.is_err();
        pushed
    }

    /// Makes `common` that of the last rows, and tells how many columns it fills.
    fn group(&mut self, common: Option<&Common>) -> Result<usize> {
        if let (Some(group), Some(common)) = (&self.group, common)
            && group.id == common.id
        {
            return Ok(common.values.len());
        }
        self.end_group();
        let Some(common) = common else {
            return Ok(0);
        };
        let mut starts = Vec::with_capacity(common.values.len());
        for ((name, kind), value) in self.columns.iter_mut().zip(&common.values) {
            kind.accept(value, self.count);
            starts.push(kind.column.end());
            kind.push(name, value, self.count)?;
        }
        self.group = Some(Group {
            id: common.id,
            before: self.count,
            starts,
        });
        Ok(common.values.len())
    }

    /// Repeats what the last rows have in common for each of them.
    fn end_group(&mut self) {
        let Some(group) = self.group.take() else {
            return;
        };
        let rows = self.count - group.before;
        for ((_, kind), start) in self.columns.iter_mut().zip(group.starts) {
            kind.column.repeat(start, rows);
        }
    }

    /// Adds a row to all columns but the first ones.
    fn push<'r, 'a: 'r>(
        &mut self,
        first: usize,
        mut row: impl Iterator<Item = &'r Field<'a>>,
    ) -> Result<()> {
        if self.count == self.room {
            self.room *= GROWTH;
            for (_, kind) in &mut self.columns[first..] {
                kind.column.reserve(self.count);
            }
        }
        for (name, kind) in self.columns.iter_mut().skip(first) {
            let value = row
                .next()
                .ok_or_else(|| failure("a row that is too short"))?;
            kind.push(name, value, self.count)?;
        }
        if row.next().is_some() {
            return Err(failure("a row that is too long"));
        }
        self.count += 1;
        Ok(())
    }

    /// Makes it one without rows, whose columns have the room they got. Tells how many bytes that is, or
    /// nothing when it was made for other rows than most and is of no use for others.
    pub fn clear(&mut self) -> Option<usize> {
        self.count = 0;
        self.room = 1;
        self.group = None;
        let mut room = 0;
        let mut is_usual = !self.is_broken;
        for (_, kind) in &mut self.columns {
            kind.column.clear();
            room += kind.column.room();
            is_usual &= !kind.is_changed;
        }
        is_usual.then_some(room)
    }

    /// Ends it: what follows needs all of its rows.
    pub fn close(&mut self) -> Result<()> {
        self.end_group();
        if self.is_broken {
            return Err(failure("a row did not fit its table"));
        }
        Ok(())
    }

    /// How many bytes its rows take.
    pub fn size(&self) -> usize {
        let columns = self.columns.iter();
        columns.map(|(_, kind)| kind.column.size()).sum()
    }

    /// Adds the rows of another block for the same insert, when it has columns of the same types. Both
    /// are closed.
    pub fn append(&mut self, other: &Self) -> bool {
        if self.columns.is_empty() {
            self.columns.clone_from(&other.columns);
            self.count = other.count;
            return true;
        }
        let mut pairs = self.columns.iter().zip(&other.columns);
        if !pairs.all(|((_, kind), (_, same))| kind.name == same.name) {
            return false;
        }
        for ((_, kind), (_, more)) in self.columns.iter_mut().zip(&other.columns) {
            kind.column.append(&more.column);
        }
        self.count += other.count;
        true
    }

    pub fn encode(&self) -> Blocks {
        let mut out = Packer::new();
        let mut head = vec![];
        write_length(&mut head, self.columns.len());
        write_length(&mut head, self.count);
        for (name, kind) in &self.columns {
            write_text(&mut head, name.as_bytes());
            write_text(&mut head, kind.name.as_bytes());
            kind.column.write_prefix(&mut head);
            out.add(&head);
            head.clear();
            kind.column.write(&mut out);
        }
        out.add(&head);
        out.finish()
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
            is_changed: false,
        })
    }

    /// Adds a value to the column `name`, which has `count` already.
    fn push(&mut self, name: &str, value: &Field, count: usize) -> Result<()> {
        self.accept(value, count);
        let pushed = self.column.push(value);
        pushed.map_err(|e| failure(format!("column {name}: {e}")))
    }

    /// Makes it one that takes `value`.
    fn accept(&mut self, value: &Field, count: usize) {
        if matches!(value, Field::Null) {
            self.allow_nulls(count);
        }
    }

    /// The server takes a null for a value that is missing, and puts the column's default there. The
    /// column has `count` values already.
    fn allow_nulls(&mut self, count: usize) {
        let (name, kind, data) = match &mut self.column {
            Column::Plain(kind, data) => (mem::take(&mut self.name), *kind, mem::take(data)),
            Column::Dictionary(dictionary) => ("String".into(), Plain::Text, dictionary.plain()),
            _ => return,
        };
        self.is_changed = true;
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

/// Where a value begins in the one or two lists that hold those of its column.
type Start = (usize, usize);

/// A text of a JSON object, borrowed unless it has escapes.
#[derive(Deserialize, PartialEq, Eq, PartialOrd, Ord)]
struct Text<'a>(#[serde(borrow)] Cow<'a, str>);

impl Column {
    /// Adds a value. Lists, tuples and maps come as JSON.
    fn push(&mut self, value: &Field) -> Result<()> {
        match self {
            Self::Plain(kind, data) => kind.write(data, value)?,
            Self::Dictionary(dictionary) => match value {
                Field::Text(text) => dictionary.push(text.as_bytes()),
                _ => dictionary.push(&text(value)),
            },
            Self::Nullable(nulls, kind, data) => {
                let is_null = matches!(value, Field::Null);
                nulls.push(is_null.into());
                if is_null {
                    data.resize(data.len() + kind.size(), 0);
                } else {
                    kind.write(data, value)?;
                }
            }
            Self::Map(maps) => match value {
                Field::Map(map) => maps.push(map),
                Field::Shared(shared) => maps.push(&shared.map),
                _ => maps.push_json(&text(value))?,
            },
            Self::Array(..) | Self::Tuple(_) => {
                let json = match value {
                    Field::Null => Json::Array(vec![]),
                    _ => serde_json::from_slice(&text(value)).map_err(failure)?,
                };
                self.push_json(&json)?;
            }
        }
        Ok(())
    }

    /// Adds the values of another column of the same type.
    fn append(&mut self, other: &Self) {
        match (self, other) {
            (Self::Plain(_, data), Self::Plain(_, more)) => data.extend_from_slice(more),
            (Self::Dictionary(dictionary), Self::Dictionary(more)) => dictionary.append(more),
            (Self::Nullable(nulls, _, data), Self::Nullable(more_nulls, _, more)) => {
                nulls.extend_from_slice(more_nulls);
                data.extend_from_slice(more);
            }
            (Self::Array(ends, items), Self::Array(more_ends, more)) => {
                append_ends(ends, more_ends);
                items.append(more);
            }
            (Self::Map(maps), Self::Map(more)) => maps.append(more),
            (Self::Tuple(columns), Self::Tuple(more)) => {
                let pairs = columns.iter_mut().zip(more);
                pairs.for_each(|(column, more)| column.append(more));
            }
            _ => unreachable!("columns of one type are alike"),
        }
    }

    /// Drops the values, but not the room for them.
    fn clear(&mut self) {
        match self {
            Self::Plain(_, data) => data.clear(),
            Self::Dictionary(dictionary) => dictionary.clear(),
            Self::Nullable(nulls, _, data) => {
                nulls.clear();
                data.clear();
            }
            Self::Array(ends, items) => {
                ends.clear();
                items.clear();
            }
            Self::Map(maps) => maps.clear(),
            Self::Tuple(columns) => columns.iter_mut().for_each(Self::clear),
        }
    }

    fn size(&self) -> usize {
        match self {
            Self::Plain(_, data) => data.len(),
            Self::Dictionary(dictionary) => dictionary.size(),
            Self::Nullable(nulls, _, data) => nulls.len() + data.len(),
            Self::Array(ends, items) => 8 * ends.len() + items.size(),
            Self::Map(maps) => 8 * maps.ends.len() + maps.keys.size() + maps.values.len(),
            Self::Tuple(columns) => columns.iter().map(Self::size).sum(),
        }
    }

    /// About how many bytes there is room for.
    fn room(&self) -> usize {
        match self {
            Self::Plain(_, data) => data.capacity(),
            Self::Dictionary(dictionary) => dictionary.room(),
            Self::Nullable(nulls, _, data) => nulls.capacity() + data.capacity(),
            Self::Array(ends, items) => 8 * ends.capacity() + items.room(),
            Self::Map(maps) => 8 * maps.ends.capacity() + maps.keys.room() + maps.values.capacity(),
            Self::Tuple(columns) => columns.iter().map(Self::room).sum(),
        }
    }

    /// Where the next value begins. Lists and tuples do not tell.
    fn end(&self) -> Start {
        match self {
            Self::Plain(_, data) => (data.len(), 0),
            Self::Dictionary(dictionary) => (dictionary.values.len(), 0),
            Self::Nullable(nulls, _, data) => (nulls.len(), data.len()),
            Self::Map(maps) => maps.end(),
            Self::Array(..) | Self::Tuple(_) => (0, 0),
        }
    }

    /// Has the last value, which begins at `start`, `times` times. No column of a list or a tuple is
    /// among those that rows have in common.
    fn repeat(&mut self, start: Start, times: usize) {
        match self {
            Self::Plain(_, data) => repeat(data, start.0, times),
            Self::Dictionary(dictionary) => repeat(&mut dictionary.values, start.0, times),
            Self::Nullable(nulls, _, data) => {
                repeat(nulls, start.0, times);
                repeat(data, start.1, times);
            }
            Self::Map(maps) => maps.repeat(start, times),
            Self::Array(..) | Self::Tuple(_) => unreachable!("rows have no list in common"),
        }
    }

    /// Makes room for more values like the `count` there are.
    fn reserve(&mut self, count: usize) {
        match self {
            Self::Plain(_, data) => reserve(data, count),
            Self::Dictionary(dictionary) => reserve(&mut dictionary.values, count),
            Self::Nullable(nulls, _, data) => {
                reserve(nulls, count);
                reserve(data, count);
            }
            Self::Map(maps) => {
                reserve(&mut maps.ends, count);
                reserve(&mut maps.keys.values, count);
                reserve(&mut maps.values, count);
            }
            Self::Array(..) | Self::Tuple(_) => {}
        }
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
            (column, Json::String(text)) => column.push(&Field::Text(text)),
            (column, Json::Number(number)) => column.push(&match number.as_i64() {
                Some(whole) => Field::Integer(whole),
                None => Field::Real(number.as_f64().unwrap_or(f64::NAN)),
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

    fn write(&self, out: &mut Packer) {
        match self {
            Self::Plain(_, data) => out.add(data),
            Self::Dictionary(dictionary) => dictionary.write(out),
            Self::Nullable(nulls, _, data) => {
                out.add(nulls);
                out.add(data);
            }
            Self::Array(ends, items) => {
                write_ends(out, ends);
                items.write(out);
            }
            Self::Map(maps) => maps.write(out),
            Self::Tuple(columns) => columns.iter().for_each(|column| column.write(out)),
        }
    }
}

fn reserve<T>(items: &mut Vec<T>, count: usize) {
    let each = items.len().div_ceil(count);
    let more = each.saturating_mul((GROWTH - 1) * count);
    items.reserve(more.min(MAX_ROOM));
}

/// Has what is from `start` on `times` times behind each other.
fn repeat<T: Copy>(items: &mut Vec<T>, start: usize, times: usize) {
    let end = start + times * (items.len() - start);
    items.reserve(end.saturating_sub(items.len()));
    while items.len() < end {
        let there = items.len() - start;
        items.extend_from_within(start..start + there.min(end - items.len()));
    }
}

fn add_end(ends: &mut Vec<u64>, items: usize) {
    ends.push(ends.last().unwrap_or(&0) + items as u64);
}

/// Adds the ends in another list, whose items are behind those of the first.
fn append_ends(ends: &mut Vec<u64>, more: &[u64]) {
    let items = *ends.last().unwrap_or(&0);
    ends.extend(more.iter().map(|end| items + end));
}

/// Maps from text to text. A JSON that is the same as the one before is not read again.
#[derive(Clone, Default)]
struct Maps {
    ends: Vec<u64>,
    keys: Dictionary,
    values: Vec<u8>,
    /// Where the names of a map are, by what they are known.
    names: Vec<(u64, usize)>,
    /// The last map, if it came as JSON.
    json: Option<Vec<u8>>,
    /// Where the last map begins.
    last: Start,
}

impl Maps {
    fn clear(&mut self) {
        self.ends.clear();
        self.keys.clear();
        self.values.clear();
        self.names.clear();
        self.json = None;
        self.last = Start::default();
    }

    fn append(&mut self, other: &Self) {
        append_ends(&mut self.ends, &other.ends);
        self.keys.append(&other.keys);
        self.values.extend_from_slice(&other.values);
        self.json = None;
    }

    /// The number of keys, and that of the bytes of the values.
    fn end(&self) -> Start {
        (self.keys.values.len(), self.values.len())
    }

    fn push(&mut self, map: &Map) {
        let start = self.end();
        let entries = map.iter();
        let known = map.names().and_then(|names| {
            let known = self.names.iter().find(|(known, _)| *known == names);
            known.map(|(_, start)| *start)
        });
        if let Some(known) = known {
            self.keys
                .values
                .extend_from_within(known..known + entries.len());
            for (_, value) in entries {
                write_text(&mut self.values, value.as_bytes());
            }
        } else {
            // Maps in one column mostly have the same keys, in the same order.
            for (likely, (key, value)) in (self.last.0..).zip(entries) {
                let known = self.keys.values[..start.0].get(likely).copied();
                self.keys.push_likely(key.as_bytes(), known);
                write_text(&mut self.values, value.as_bytes());
            }
            if self.names.len() < MOST_NAMES {
                self.names.extend(map.names().map(|names| (names, start.0)));
            }
        }
        self.json = None;
        self.finish(start);
    }

    /// Ends the map that begins at `start`.
    fn finish(&mut self, start: Start) {
        self.last = start;
        self.ends.push(self.keys.values.len() as u64);
    }

    fn push_json(&mut self, json: &[u8]) -> Result<()> {
        let json = if json.is_empty() { b"{}" } else { json };
        let start = self.end();
        if self.json.as_deref() == Some(json) {
            self.keys.values.extend_from_within(self.last.0..);
            self.values.extend_from_within(self.last.1..);
        } else {
            self.read(json).map_err(failure)?;
            self.json = Some(json.into());
        }
        self.finish(start);
        Ok(())
    }

    /// Has the last map, which begins at `start`, `times` times.
    fn repeat(&mut self, start: Start, times: usize) {
        let entries = self.keys.values.len() - start.0;
        repeat(&mut self.keys.values, start.0, times);
        repeat(&mut self.values, start.1, times);
        self.ends
            .extend((2..=times).map(|time| (start.0 + time * entries) as u64));
    }

    /// Its keys have to be sorted, because a map in a sorting key is compared in the order it was written
    /// in. Ingest writes them so; other maps are sorted first.
    fn read(&mut self, json: &[u8]) -> serde_json::Result<()> {
        let mut reader = serde_json::Deserializer::from_slice(json);
        let (keys, values) = self.end();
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

    fn write(&self, out: &mut Packer) {
        write_ends(out, &self.ends);
        self.keys.write(out);
        out.add(&self.values);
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
    /// Finds a place by the text there.
    places: HashTable<u32>,
    hasher: DefaultHashBuilder,
    /// The different texts, each behind its length, and where each of them is.
    texts: Vec<u8>,
    ranges: Vec<Range<usize>>,
    values: Vec<u32>,
}

impl Dictionary {
    /// Of the format, as is `FLAGS`: the block brings its own texts, and has no others.
    const VERSION: u64 = 1;
    const FLAGS: u64 = 1 << 9 | 1 << 10;

    fn clear(&mut self) {
        self.places.clear();
        self.texts.clear();
        self.ranges.clear();
        self.values.clear();
    }

    fn size(&self) -> usize {
        self.texts.len() + 4 * self.values.len()
    }

    fn room(&self) -> usize {
        self.texts.capacity() + 16 * self.ranges.capacity() + 4 * self.values.capacity()
    }

    fn push(&mut self, text: &[u8]) {
        let last = self.values.last().copied();
        self.push_likely(text, last);
    }

    fn append(&mut self, other: &Self) {
        let texts = other.ranges.iter().map(|range| &other.texts[range.clone()]);
        let places: Vec<_> = texts.map(|text| self.place(text)).collect();
        let values = other.values.iter().map(|place| places[*place as usize]);
        self.values.extend(values);
    }

    /// Adds a text that is probably the one at a known place.
    fn push_likely(&mut self, text: &[u8], likely: Option<u32>) {
        let known = likely.filter(|place| self.text(*place) == text);
        let place = known.unwrap_or_else(|| self.place(text));
        self.values.push(place);
    }

    fn text(&self, place: u32) -> &[u8] {
        &self.texts[self.ranges[place as usize].clone()]
    }

    fn place(&mut self, text: &[u8]) -> u32 {
        let hash = self.hasher.hash_one(text);
        let same = |place: &u32| self.text(*place) == text;
        if let Some(place) = self.places.find(hash, same) {
            return *place;
        }
        let place = self.ranges.len() as u32;
        write_text(&mut self.texts, text);
        let end = self.texts.len();
        self.ranges.push(end - text.len()..end);
        let Self {
            places,
            hasher,
            texts,
            ranges,
            ..
        } = self;
        places.insert_unique(hash, place, |place| {
            hasher.hash_one(&texts[ranges[*place as usize].clone()])
        });
        place
    }

    /// All values as a column of plain texts.
    fn plain(&self) -> Vec<u8> {
        let mut data = vec![];
        for place in &self.values {
            write_text(&mut data, self.text(*place));
        }
        data
    }

    fn write(&self, out: &mut Packer) {
        if self.values.is_empty() {
            return;
        }
        let (width, size) = match self.ranges.len() {
            0..=0x100 => (0, 1),
            0x101..=0x1_0000 => (1, 2),
            _ => (2, 4),
        };
        out.add(&(Self::FLAGS | width).to_le_bytes());
        out.add(&(self.ranges.len() as u64).to_le_bytes());
        out.add(&self.texts);
        out.add(&(self.values.len() as u64).to_le_bytes());
        let mut places = Vec::with_capacity(size * self.values.len());
        match size {
            1 => places.extend(self.values.iter().map(|place| *place as u8)),
            _ => {
                for place in &self.values {
                    places.extend_from_slice(&place.to_le_bytes()[..size]);
                }
            }
        }
        out.add(&places);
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

    fn write(self, out: &mut Vec<u8>, value: &Field) -> Result<()> {
        match (self, value) {
            (Self::Text, Field::Text(text)) => write_text(out, text.as_bytes()),
            (Self::Text, Field::Hex(bytes)) => write_hex(out, bytes),
            (Self::Text, Field::Joined([first, second])) => {
                write_length(out, first.len() + second.len());
                out.extend_from_slice(first);
                out.extend_from_slice(second);
            }
            (Self::Text, _) => write_text(out, &text(value)),
            (Self::Uuid, _) => {
                let id = match value {
                    Field::Id(id) => *id,
                    _ => Uuid::try_parse_ascii(&text(value)).map_err(failure)?,
                };
                // Two numbers of eight bytes, each the lowest byte first.
                let (high, low) = id.as_u64_pair();
                let swapped = u128::from(low) << 64 | u128::from(high);
                out.extend_from_slice(&swapped.to_le_bytes());
            }
            (Self::Integer(size), _) => {
                let bytes = (integer(value)? as u64).to_le_bytes();
                // Each size on its own is one move instead of a call.
                match size {
                    1 => out.push(bytes[0]),
                    2 => out.extend_from_slice(&bytes[..2]),
                    4 => out.extend_from_slice(&bytes[..4]),
                    _ => out.extend_from_slice(&bytes),
                }
            }
            (Self::Float32, _) => out.extend_from_slice(&(float(value)? as f32).to_le_bytes()),
            (Self::Float64, _) => out.extend_from_slice(&float(value)?.to_le_bytes()),
            (Self::DateTime, _) => {
                let seconds = match value {
                    Field::Time(nanos) => nanos.div_euclid(NANOS),
                    _ => match time(&text(value))? {
                        at if at == UNSET => 0,
                        at => at.timestamp(),
                    },
                };
                out.extend_from_slice(&(seconds as u32).to_le_bytes());
            }
            (Self::DateTime64(step), _) => {
                let nanos = match value {
                    Field::Time(nanos) => *nanos,
                    _ => match time(&text(value))? {
                        at if at == UNSET => 0,
                        at => nanos(at),
                    },
                };
                out.extend_from_slice(&(nanos / step).to_le_bytes());
            }
        }
        Ok(())
    }
}

/// Go counts in 64 bits, where a time that is too far away becomes another one.
fn nanos(at: DateTime<Utc>) -> i64 {
    let whole = at.timestamp().wrapping_mul(NANOS);
    whole.wrapping_add(at.timestamp_subsec_nanos().into())
}

impl<'a> From<ValueRef<'a>> for Field<'a> {
    fn from(value: ValueRef<'a>) -> Self {
        match value {
            ValueRef::Null => Self::Null,
            ValueRef::Integer(number) => Self::Integer(number),
            ValueRef::Real(number) => Self::Real(number),
            ValueRef::Text(bytes) | ValueRef::Blob(bytes) => Self::Bytes(bytes),
        }
    }
}

fn text<'a>(value: &Field<'a>) -> Cow<'a, [u8]> {
    let text = match *value {
        Field::Null => return Cow::default(),
        Field::Text(text) => return text.as_bytes().into(),
        Field::Bytes(bytes) => return bytes.into(),
        Field::Joined(pieces) => return pieces.concat().into(),
        Field::Flag(flag) => i64::from(flag).to_string(),
        Field::Integer(number) => number.to_string(),
        Field::Unsigned(number) => number.to_string(),
        Field::Real(number) => number.to_string(),
        Field::Id(id) => id.to_string(),
        Field::Time(nanos) => stamp(DateTime::from_timestamp_nanos(nanos)),
        Field::Hex(bytes) => hex::encode(bytes),
        Field::Map(map) => map.to_json(),
        Field::Shared(shared) => shared.map.to_json(),
        Field::Otlp(otlp) => return otlp.whole().into(),
    };
    text.into_bytes().into()
}

/// Wide enough for 64 bits with and without a sign, which the server tells apart.
fn integer(value: &Field) -> Result<i128> {
    match *value {
        Field::Integer(number) => Ok(number.into()),
        Field::Unsigned(number) => Ok(number.into()),
        Field::Flag(flag) => Ok(flag.into()),
        Field::Real(number) if number.fract() == 0. => Ok(number as i128),
        _ => String::from_utf8_lossy(&text(value))
            .parse()
            .map_err(failure),
    }
}

fn float(value: &Field) -> Result<f64> {
    match *value {
        Field::Integer(number) => Ok(number as f64),
        Field::Real(number) => Ok(number),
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
fn write_ends(out: &mut Packer, ends: &[u64]) {
    let mut bytes = Vec::with_capacity(8 * ends.len());
    for end in ends {
        bytes.extend_from_slice(&end.to_le_bytes());
    }
    out.add(&bytes);
}

fn write_length(out: &mut Vec<u8>, mut length: usize) {
    while length >= 0x80 {
        out.push(length as u8 | 0x80);
        length >>= 7;
    }
    out.push(length as u8);
}

fn write_text(out: &mut Vec<u8>, text: &[u8]) {
    write_length(out, text.len());
    out.extend_from_slice(text);
}

fn write_hex(out: &mut Vec<u8>, bytes: &[u8]) {
    write_length(out, 2 * bytes.len());
    let start = out.len();
    out.resize(start + 2 * bytes.len(), 0);
    let (digits, _) = out[start..].as_chunks_mut();
    for (digits, byte) in digits.iter_mut().zip(bytes) {
        *digits = [digit(byte >> 4), digit(byte & 15)];
    }
}

/// Without a table, so that the compiler makes it of many at once.
fn digit(value: u8) -> u8 {
    let letters = if value > 9 { b'a' - b'0' - 10 } else { 0 };
    b'0' + value + letters
}

#[cfg(test)]
mod tests {
    use rusqlite::types::Value;

    use super::*;
    use crate::db::telemetry::Shared;

    fn text(text: &str) -> Value {
        Value::Text(text.into())
    }

    fn field(value: &Value) -> Field<'_> {
        ValueRef::from(value).into()
    }

    /// What the server gets.
    fn sent(block: &mut Block) -> Vec<u8> {
        block.close().unwrap();
        block.encode().unpacked()
    }

    /// The bytes of a column after its name and type, and the type it was sent as.
    fn column(kind: &str, values: Vec<Value>) -> (String, Vec<u8>) {
        let types = Types::new([("c", kind)].into_iter());
        let mut block = types.block(&["c".into()]).unwrap();
        let count = values.len() as u8;
        for value in &values {
            block.add(None, [&field(value)]).unwrap();
        }
        let block = sent(&mut block);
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
    fn what_rows_have_in_common_is_written_for_each() {
        let types = [
            ("a", "LowCardinality(String)"),
            ("b", "String"),
            ("c", "Map(LowCardinality(String), String)"),
            ("d", "Nullable(Int64)"),
            ("e", "Int32"),
        ];
        let names = types.map(|(name, _)| name.to_owned());
        let types = Types::new(types.into_iter());
        let map = Map::new(vec![("x", "1".into()), ("y", "2".into())]);
        let mut whole = types.block(&names).unwrap();
        let mut apart = types.block(&names).unwrap();
        // The second time in the columns of the first.
        for _ in 0..2 {
            for (name, rows) in [("p", 3), ("q", 1), ("", 40), ("p", 2)] {
                let number = match rows {
                    1 => Field::Null,
                    _ => Field::Integer(rows),
                };
                let values = vec![
                    Field::Text(name),
                    Field::Text(name),
                    Field::Map(&map),
                    number,
                ];
                let common = Common::new(values);
                for row in (0..rows).map(Field::Integer) {
                    apart.add(Some(&common), [&row]).unwrap();
                    let all = common.values.iter().chain([&row]);
                    whole.add(None, all).unwrap();
                }
            }
            assert_eq!(whole.count, 46);
            let written = [&mut whole, &mut apart].map(sent);
            assert!(written[0] == written[1]);
            assert!(whole.clear().is_some() && apart.clear().is_some());
        }
    }

    #[test]
    fn blocks_that_are_joined_are_one_with_all_rows() {
        let types = [
            ("a", "LowCardinality(String)"),
            ("b", "String"),
            ("c", "Map(LowCardinality(String), String)"),
            ("d", "Nullable(Int64)"),
            ("e", "Array(Tuple(Int32, Array(String)))"),
        ];
        let names = types.map(|(name, _)| name.to_owned());
        let types = Types::new(types.into_iter());
        let mut whole = types.block(&names).unwrap();
        let mut joined = Block::default();
        for upload in [3, 1, 0, 300, 2] {
            let mut own = types.block(&names).unwrap();
            for row in 0..upload {
                let (name, number) = (format!("{}", row % 7), Field::Integer(row));
                let map = Map::new(vec![("x", name.as_str().into()), (&name, "2".into())]);
                let list = format!(r#"[[{row},["a","{name}"]],[1,[]]]"#);
                let row = [
                    Field::Text(&name),
                    Field::Text(&name),
                    Field::Map(&map),
                    if row == 1 { Field::Null } else { number },
                    Field::Text(if row == 2 { "[]" } else { &list }),
                ];
                own.add(None, &row).unwrap();
                whole.add(None, &row).unwrap();
            }
            own.close().unwrap();
            assert!(joined.append(&own));
        }
        assert_eq!(joined.count, 306);
        assert_eq!(joined.size(), whole.size());
        assert!(sent(&mut joined) == sent(&mut whole));
    }

    #[test]
    fn blocks_with_other_types_are_not_joined() {
        let types = Types::new([("a", "String")].into_iter());
        let block = |value: Field| {
            let mut block = types.block(&["a".into()]).unwrap();
            block.add(None, [&value]).unwrap();
            block
        };
        let (mut usual, mut other) = (block(Field::Text("a")), block(Field::Null));
        assert!(!usual.append(&other));
        assert_eq!(usual.count, 1);
        assert!(usual.clear().is_some() && other.clear().is_none());
    }

    #[test]
    fn a_block_keeps_its_rows_when_it_grows() {
        let texts: Vec<_> = (0..3 * GROWTH * GROWTH)
            .map(|row| row.to_string())
            .collect();
        let mut expected = vec![];
        for text in &texts {
            write_text(&mut expected, text.as_bytes());
        }
        for kind in [
            "String",
            "Nullable(String)",
            "Map(LowCardinality(String), String)",
        ] {
            let types = Types::new([("c", kind)].into_iter());
            let mut block = types.block(&["c".into()]).unwrap();
            for text in &texts {
                let map = Map::new(vec![("k", text.into())]);
                let is_map = kind.starts_with("Map");
                let value = if is_map {
                    Field::Map(&map)
                } else {
                    Field::Text(text)
                };
                block.add(None, [&value]).unwrap();
            }
            assert_eq!(block.count, texts.len());
            let block = sent(&mut block);
            assert!(block.ends_with(&expected), "{kind}");
        }
    }

    #[test]
    fn every_byte_has_two_digits() {
        let all: Vec<u8> = (0..=255).collect();
        let mut out = vec![];
        write_hex(&mut out, &all);
        assert_eq!(out[..2], [0x80, 4], "the length");
        assert_eq!(out[2..], *hex::encode(&all).as_bytes());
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
        many.for_each(|value| dictionary.push(&super::text(&field(&value))));
        let mut out = Packer::new();
        dictionary.write(&mut out);
        let out = out.finish().unpacked();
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
            let refused = block.add(None, [&Field::Text(value)]).unwrap_err();
            assert!(refused.to_string().contains(name), "{name}");
            block.add(None, [&Field::Text(valid)]).unwrap();
            assert!(block.close().is_err(), "{name}: other rows are not sent");
        }
    }

    fn written<'a>(kind: &str, values: impl IntoIterator<Item = Field<'a>>) -> Vec<u8> {
        let types = Types::new([("c", kind)].into_iter());
        let mut block = types.block(&["c".into()]).unwrap();
        for value in values {
            block.add(None, [&value]).unwrap();
        }
        sent(&mut block)
    }

    #[test]
    fn a_value_is_written_like_its_text() {
        let id = Uuid::from_u128(0x0123_4567_89ab_cdef_0123_4567_89ab_cdef);
        let mut values = vec![
            ("UUID", Field::Id(id), id.to_string()),
            ("String", Field::Id(id), id.to_string()),
            ("String", Field::Hex(&[0, 0xa5, 0xff]), "00a5ff".into()),
            ("LowCardinality(String)", Field::Hex(&[]), String::new()),
            ("String", Field::Joined(&[b"ab", b"c"]), "abc".into()),
            ("UInt8", Field::Flag(true), "1".into()),
            ("UInt64", Field::Unsigned(u64::MAX), u64::MAX.to_string()),
        ];
        for nanos in [0, 1, -1, 1_772_391_601_123_456_789, i64::MAX] {
            let time = stamp(DateTime::from_timestamp_nanos(nanos));
            for kind in [
                "DateTime64(9, 'UTC')",
                "DateTime64(3)",
                "DateTime",
                "String",
            ] {
                values.push((kind, Field::Time(nanos), time.clone()));
            }
        }
        for (kind, value, text) in values {
            let expected = written(kind, [Field::Text(&text)]);
            assert_eq!(written(kind, [value]), expected, "{kind} {text}");
        }
    }

    #[test]
    fn a_map_is_written_like_its_json() {
        let names = [
            "b a c b",
            "a b c",
            "a b c",
            "",
            "a c",
            "b c d",
            "d",
            "a b c d e",
            "e",
            "",
        ];
        let maps = names.iter().enumerate().map(|(row, names)| {
            let entries = names.split_whitespace().enumerate();
            Map::new(
                entries
                    .map(|(at, name)| (name, format!("\"{}\n", row / 2 * at).into()))
                    .collect(),
            )
        });
        let maps: Vec<Map> = maps.collect();
        let json: Vec<_> = maps.iter().map(Map::to_json).collect();
        let shared: Vec<Shared> = maps.iter().map(|map| map.clone().into()).collect();
        let twice = |row: usize| [row, row];
        let rows: Vec<_> = (0..maps.len()).flat_map(twice).collect();

        let as_json = |row: &usize| Field::Text(&json[*row]);
        let as_map = |row: &usize| Field::Map(&maps[*row]);
        let as_shared = |row: &usize| Field::Shared(&shared[*row]);
        let kind = "Map(LowCardinality(String), String)";
        let expected = written(kind, rows.iter().map(as_json));
        assert_eq!(written(kind, rows.iter().map(as_map)), expected);
        assert_eq!(written(kind, rows.iter().map(as_shared)), expected);
        let mixed = rows.iter().enumerate().map(|(at, row)| match at % 3 {
            0 => as_map(row),
            1 => as_shared(row),
            _ => as_json(row),
        });
        assert_eq!(written(kind, mixed), expected);
    }
}
