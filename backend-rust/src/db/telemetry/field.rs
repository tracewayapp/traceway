//! Values as an upload has them. A store that keeps them as they are takes them so, and only one that
//! keeps a text gets a text.

#[cfg(not(feature = "pgch"))]
use std::cell::OnceCell;
use std::{
    borrow::Cow,
    collections::BTreeMap,
    mem,
    sync::atomic::{AtomicU64, Ordering::Relaxed},
};

use serde::{Serialize, Serializer};
use uuid::Uuid;

#[derive(Clone, Copy)]
pub enum Field<'a> {
    #[cfg(feature = "pgch")]
    Null,
    Flag(bool),
    Integer(i64),
    /// Only DuckDB has a type for it, and it is a text in SQLite.
    Unsigned(u64),
    Real(f64),
    Text(&'a str),
    Bytes(&'a [u8]),
    /// Bytes in two pieces.
    #[cfg(feature = "pgch")]
    Joined(&'a [&'a [u8]; 2]),
    Id(Uuid),
    /// Nanoseconds since 1970.
    Time(i64),
    /// Bytes that are shown as hexadecimal digits.
    Hex(&'a [u8]),
    Map(&'a Map<'a>),
    Shared(&'a Shared<'a>),
    Otlp(&'a Otlp<'a>),
}

impl Field<'_> {
    /// Whether it is a text with nothing in it.
    pub fn is_empty(self) -> bool {
        matches!(self, Self::Text("") | Self::Hex([]))
    }
}

/// A number that nothing else is known by.
pub fn new_id() -> u64 {
    static LAST: AtomicU64 = AtomicU64::new(0);
    LAST.fetch_add(1, Relaxed) + 1
}

/// Sorts entries by their names. Of several with one name the last counts.
pub fn sort<T>(entries: &mut Vec<(&str, T)>) {
    if entries.is_sorted_by(|a, b| a.0 < b.0) {
        return;
    }
    entries.sort_by_key(|(name, _)| *name);
    entries.dedup_by(|later, earlier| {
        let is_same = later.0 == earlier.0;
        if is_same {
            mem::swap(later, earlier);
        }
        is_same
    });
}

/// Texts by name, sorted and each name once, as the maps of a store have to be.
#[derive(Clone, Default, Debug, PartialEq)]
pub struct Map<'a> {
    entries: Vec<(&'a str, Cow<'a, str>)>,
    /// Another map with the same number, unless it is zero, has the same names.
    names: u64,
}

impl<'a> Map<'a> {
    /// Of several entries with one name the last counts.
    pub fn new(mut entries: Vec<(&'a str, Cow<'a, str>)>) -> Self {
        sort(&mut entries);
        Self { entries, names: 0 }
    }

    /// Has these entries instead, which are sorted, and tells how many they are. `names` is a number
    /// that only maps with the same names get.
    pub fn refill(
        &mut self,
        sorted: impl Iterator<Item = (&'a str, Cow<'a, str>)>,
        names: u64,
    ) -> usize {
        self.entries.clear();
        self.entries.extend(sorted);
        self.names = names;
        self.entries.len()
    }

    /// By which the names are known, if they are.
    #[cfg(feature = "pgch")]
    pub fn names(&self) -> Option<u64> {
        (self.names > 0).then_some(self.names)
    }

    pub fn iter(&self) -> impl ExactSizeIterator<Item = (&'a str, &str)> {
        self.entries.iter().map(|(name, value)| (*name, &**value))
    }

    pub fn get(&self, name: &str) -> Option<&str> {
        let place = self.entries.binary_search_by_key(&name, |(name, _)| name);
        place.ok().map(|place| &*self.entries[place].1)
    }

    pub fn get_mut(&mut self, name: &str) -> Option<&mut Cow<'a, str>> {
        let place = self.entries.binary_search_by_key(&name, |(name, _)| name);
        place.ok().map(|place| &mut self.entries[place].1)
    }

    pub fn retain(&mut self, mut keep: impl FnMut(&str, &str) -> bool) {
        self.entries.retain(|(name, value)| keep(name, value));
        self.names = 0;
    }

    pub fn to_fields(&self) -> BTreeMap<String, String> {
        let owned = |(name, value): (&str, &str)| (name.to_owned(), value.to_owned());
        self.iter().map(owned).collect()
    }

    pub fn to_json(&self) -> String {
        serde_json::to_string(self).expect("texts are always JSON")
    }
}

impl<'a> From<&'a BTreeMap<String, String>> for Map<'a> {
    fn from(fields: &'a BTreeMap<String, String>) -> Self {
        let entries = fields.iter();
        let entries = entries.map(|(name, value)| (&**name, (&**value).into()));
        Self {
            entries: entries.collect(),
            names: 0,
        }
    }
}

impl Serialize for Map<'_> {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.collect_map(self.iter())
    }
}

/// A map that many rows have, such as the attributes of their resource.
pub struct Shared<'a> {
    pub map: Map<'a>,
    #[cfg(not(feature = "pgch"))]
    json: OnceCell<String>,
}

impl<'a> From<Map<'a>> for Shared<'a> {
    fn from(map: Map<'a>) -> Self {
        Self {
            map,
            #[cfg(not(feature = "pgch"))]
            json: OnceCell::new(),
        }
    }
}

/// What many rows behind each other have in their first columns, such as all that is known of the
/// program that sent them. ClickHouse's columns get it once, and repeat it when the last of the rows
/// is there.
pub struct Common<'a> {
    pub values: Vec<Field<'a>>,
    /// By which it is known again.
    #[cfg(feature = "pgch")]
    pub id: u64,
}

impl<'a> Common<'a> {
    pub fn new(values: Vec<Field<'a>>) -> Self {
        Self {
            values,
            #[cfg(feature = "pgch")]
            id: new_id(),
        }
    }
}

/// The message a span came in, without the others in it.
pub struct Otlp<'a> {
    /// What of the resource is before its scope, and what is after it.
    pub resource: [&'a [u8]; 2],
    /// The same of the scope and its span.
    pub scope: [&'a [u8]; 2],
    pub span: &'a [u8],
}

#[cfg(not(feature = "pgch"))]
mod to_sql {
    use chrono::DateTime;
    #[cfg(feature = "duckdb")]
    use duckdb::types::{ToSqlOutput, Value, ValueRef};
    #[cfg(not(feature = "duckdb"))]
    use rusqlite::types::{ToSqlOutput, Value, ValueRef};

    use super::Field;
    use crate::{
        db::telemetry::{Result, ToSql},
        time::stamp,
    };

    impl ToSql for Field<'_> {
        fn to_sql(&self) -> Result<ToSqlOutput<'_>> {
            let text = match self {
                Self::Flag(flag) => return flag.to_sql(),
                Self::Integer(number) => return number.to_sql(),
                Self::Real(number) => return number.to_sql(),
                Self::Text(text) => return text.to_sql(),
                Self::Bytes(bytes) => return Ok(ToSqlOutput::Borrowed(ValueRef::Blob(bytes))),
                Self::Shared(shared) => {
                    let json = shared.json.get_or_init(|| shared.map.to_json());
                    return Ok(ToSqlOutput::Borrowed(ValueRef::Text(json.as_bytes())));
                }
                Self::Otlp(otlp) => {
                    return Ok(ToSqlOutput::Owned(Value::Blob(otlp.whole())));
                }
                Self::Unsigned(number) => number.to_string(),
                Self::Id(id) => id.to_string(),
                Self::Time(nanos) => stamp(DateTime::from_timestamp_nanos(*nanos)),
                Self::Hex(bytes) => hex::encode(bytes),
                Self::Map(map) => map.to_json(),
            };
            Ok(ToSqlOutput::Owned(Value::Text(text)))
        }
    }
}

impl Otlp<'_> {
    /// The message with this span only.
    pub fn whole(&self) -> Vec<u8> {
        use prost::encoding::{WireType, encode_key, encode_varint, key_len};

        let [before, after] = self.resource;
        let [scope_before, scope_after] = self.scope;
        let within = |out: &mut Vec<u8>, size: usize| {
            encode_key(2, WireType::LengthDelimited, out);
            encode_varint(size as u64, out);
        };
        let span = key_len(2) + prost::length_delimiter_len(self.span.len()) + self.span.len();
        let scope = scope_before.len() + span + scope_after.len();
        let mut whole = Vec::with_capacity(before.len() + scope + 16 + after.len());
        whole.extend_from_slice(before);
        within(&mut whole, scope);
        whole.extend_from_slice(scope_before);
        within(&mut whole, self.span.len());
        whole.extend_from_slice(self.span);
        whole.extend_from_slice(scope_after);
        whole.extend_from_slice(after);
        whole
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_map_is_sorted_and_the_last_of_a_name_counts() {
        let entries = [("b", "1"), ("a", "2"), ("b", "3"), ("c", ""), ("b", "4")];
        let map = Map::new(entries.map(|(name, value)| (name, value.into())).into());
        assert_eq!(map.to_json(), r#"{"a":"2","b":"4","c":""}"#);
        assert_eq!((map.get("b"), map.get("d")), (Some("4"), None));
    }
}
