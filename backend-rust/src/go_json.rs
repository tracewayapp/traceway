use axum::{
    http::{StatusCode, header},
    response::{IntoResponse, Response},
};
use serde::Serialize;
use serde_json::ser::{CompactFormatter, Formatter, Serializer};
use std::io::{self, Write};

/// A JSON response body written the way Go's `encoding/json` writes it, which is what clients of
/// the Go server parse: whole floats without a fraction, and `<`, `>`, `&` escaped.
pub struct Json<T>(pub T);

impl<T> std::ops::Deref for Json<T> {
    type Target = T;

    fn deref(&self) -> &T {
        &self.0
    }
}

impl<T: Serialize> IntoResponse for Json<T> {
    fn into_response(self) -> Response {
        match encode(&self.0) {
            Ok(body) => (
                [(header::CONTENT_TYPE, "application/json; charset=utf-8")],
                body,
            )
                .into_response(),
            Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, error.to_string()).into_response(),
        }
    }
}

pub fn encode<T: Serialize>(value: &T) -> serde_json::Result<Vec<u8>> {
    let mut body = Vec::with_capacity(128);
    value.serialize(&mut Serializer::with_formatter(&mut body, GoFormatter))?;
    Ok(body)
}

/// Puts an object's keys in the order Go declares its struct's fields; keys `keys` does not name
/// follow in the order they had.
pub fn order(value: &mut serde_json::Value, keys: &[&str]) {
    let Some(map) = value.as_object_mut() else {
        return;
    };
    let mut rest = std::mem::take(map);
    for key in keys {
        if let Some((key, item)) = rest.shift_remove_entry(*key) {
            map.insert(key, item);
        }
    }
    map.extend(rest);
}

/// Sorts an object's keys, as Go writes a map (gin.H).
pub fn sorted(mut value: serde_json::Value) -> serde_json::Value {
    if let Some(map) = value.as_object_mut() {
        map.sort_keys()
    }
    value
}

/// Sorts every object's keys, as Go writes a decoded `map[string]any`.
pub fn sorted_all(mut value: serde_json::Value) -> serde_json::Value {
    match &mut value {
        serde_json::Value::Object(map) => {
            map.sort_keys();
            for item in map.values_mut() {
                *item = sorted_all(std::mem::take(item))
            }
        }
        serde_json::Value::Array(items) => {
            for item in items {
                *item = sorted_all(std::mem::take(item))
            }
        }
        _ => {}
    }
    value
}

struct GoFormatter;

fn float(text: String, exponent: String) -> String {
    let Some((mantissa, power)) = exponent.split_once('e') else {
        return text;
    };
    let power: i32 = power.parse().unwrap_or(0);
    if (-6..21).contains(&power) {
        text
    } else if power < 0 {
        format!("{mantissa}e{power}")
    } else {
        format!("{mantissa}e+{power}")
    }
}

impl Formatter for GoFormatter {
    fn write_f32<W: ?Sized + Write>(&mut self, writer: &mut W, value: f32) -> io::Result<()> {
        writer.write_all(float(format!("{value}"), format!("{value:e}")).as_bytes())
    }

    fn write_f64<W: ?Sized + Write>(&mut self, writer: &mut W, value: f64) -> io::Result<()> {
        writer.write_all(float(format!("{value}"), format!("{value:e}")).as_bytes())
    }

    fn write_string_fragment<W: ?Sized + Write>(
        &mut self,
        writer: &mut W,
        fragment: &str,
    ) -> io::Result<()> {
        let mut rest = fragment;
        while let Some(at) = rest.find(['<', '>', '&', '\u{2028}', '\u{2029}']) {
            let found = rest[at..].chars().next().unwrap();
            CompactFormatter.write_string_fragment(writer, &rest[..at])?;
            write!(writer, "\\u{:04x}", found as u32)?;
            rest = &rest[at + found.len_utf8()..];
        }
        CompactFormatter.write_string_fragment(writer, rest)
    }

    // Go compacts RawMessage fields and HTML-escapes their strings, but
    // preserves number spellings, escapes and the order of object members.
    fn write_raw_fragment<W: ?Sized + Write>(
        &mut self,
        writer: &mut W,
        fragment: &str,
    ) -> io::Result<()> {
        let (mut start, mut quoted, mut escaped) = (0, false, false);
        for (i, b) in fragment.bytes().enumerate() {
            if escaped {
                escaped = false;
            } else if b == b'"' {
                quoted = !quoted;
            } else if quoted {
                escaped = b == b'\\';
            } else if b.is_ascii_whitespace() {
                self.write_string_fragment(writer, &fragment[start..i])?;
                start = i + 1;
            }
        }
        self.write_string_fragment(writer, &fragment[start..])
    }
}

/// Go's decoder nests values up to 10000 deep, where serde_json stops at 128.
const MAX_DEPTH: usize = 10000;

/// Equal once Go has decoded both into `any`, where 1 and 1.0 are one float64.
pub fn same(a: &Value, b: &Value) -> bool {
    match (a, b) {
        (Value::Number(a), Value::Number(b)) => a.as_f64() == b.as_f64(),
        (Value::Array(a), Value::Array(b)) => {
            a.len() == b.len() && a.iter().zip(b).all(|(a, b)| same(a, b))
        }
        (Value::Object(a), Value::Object(b)) => {
            a.len() == b.len() && a.iter().all(|(k, a)| b.get(k).is_some_and(|b| same(a, b)))
        }
        _ => a == b,
    }
}

/// Whether no array or object in the first value of `data` nests deeper than Go reads.
pub fn within_depth(data: &[u8]) -> bool {
    let (mut depth, mut quoted, mut escaped) = (0usize, false, false);
    for &b in data {
        if quoted {
            match b {
                _ if escaped => escaped = false,
                b'\\' => escaped = true,
                b'"' => quoted = false,
                _ => {}
            }
            continue;
        }
        match b {
            b'"' => quoted = true,
            b'[' | b'{' => {
                depth += 1;
                if depth > MAX_DEPTH {
                    return false;
                }
            }
            b']' | b'}' => {
                depth = depth.saturating_sub(1);
                if depth == 0 {
                    return true;
                }
            }
            _ => {}
        }
    }
    true
}

/// A deserializer over the first value of `data` as deep as Go nests, or Go's refusal.
pub fn reader(
    data: &[u8],
) -> serde_json::Result<serde_json::Deserializer<serde_json::de::SliceRead<'_>>> {
    if !within_depth(data) {
        return Err(serde::de::Error::custom("exceeded max depth"));
    }
    let mut de = serde_json::Deserializer::from_slice(data);
    de.disable_recursion_limit();
    Ok(de)
}

/// `crate::go_json::from_slice` that nests as deep as Go's `json.Unmarshal`.
pub fn from_slice<T: serde::de::DeserializeOwned>(data: &[u8]) -> serde_json::Result<T> {
    let mut de = reader(data)?;
    let value = T::deserialize(&mut de)?;
    de.end()?;
    Ok(value)
}

pub fn from_str<T: serde::de::DeserializeOwned>(text: &str) -> serde_json::Result<T> {
    from_slice(text.as_bytes())
}

/// A value read into a Rust type the way `encoding/json` reads it into a Go type: an array is no
/// struct, a null member leaves its field alone, a key matches its field ignoring case, and of
/// keys matching one field the last wins.
pub fn from_value<T: serde::de::DeserializeOwned>(value: Value) -> serde_json::Result<T> {
    T::deserialize(Go(value))
}

use serde::de::{self, DeserializeSeed, IntoDeserializer, Visitor};
use serde_json::{Map, Value};

struct Go(Value);

struct Items(std::vec::IntoIter<Value>);
impl<'de> de::SeqAccess<'de> for Items {
    type Error = serde_json::Error;
    fn next_element_seed<S: DeserializeSeed<'de>>(
        &mut self,
        seed: S,
    ) -> serde_json::Result<Option<S::Value>> {
        self.0.next().map(|v| seed.deserialize(Go(v))).transpose()
    }
    fn size_hint(&self) -> Option<usize> {
        Some(self.0.len())
    }
}

struct Members(std::vec::IntoIter<(String, Value)>, Option<Value>);
impl<'de> de::MapAccess<'de> for Members {
    type Error = serde_json::Error;
    fn next_key_seed<S: DeserializeSeed<'de>>(
        &mut self,
        seed: S,
    ) -> serde_json::Result<Option<S::Value>> {
        let Some((key, value)) = self.0.next() else {
            return Ok(None);
        };
        self.1 = Some(value);
        seed.deserialize(key.into_deserializer()).map(Some)
    }
    fn next_value_seed<S: DeserializeSeed<'de>>(
        &mut self,
        seed: S,
    ) -> serde_json::Result<S::Value> {
        seed.deserialize(Go(self.1.take().unwrap_or_default()))
    }
    fn size_hint(&self) -> Option<usize> {
        Some(self.0.len())
    }
}

fn members(map: Map<String, Value>) -> Members {
    Members(map.into_iter().collect::<Vec<_>>().into_iter(), None)
}

// serde_json reads `-0` as a float, where Go reads it into an integer as 0.
macro_rules! integers {
    ($($method:ident)*) => {$(
        fn $method<V: Visitor<'de>>(self, visitor: V) -> serde_json::Result<V::Value> {
            match &self.0 {
                Value::Number(n) if n.as_f64() == Some(0.0) && n.is_f64() => visitor.visit_u64(0),
                _ => self.deserialize_any(visitor),
            }
        }
    )*};
}

impl<'de> de::Deserializer<'de> for Go {
    type Error = serde_json::Error;
    fn deserialize_any<V: Visitor<'de>>(self, visitor: V) -> serde_json::Result<V::Value> {
        match self.0 {
            Value::Array(items) => visitor.visit_seq(Items(items.into_iter())),
            Value::Object(map) => visitor.visit_map(members(map)),
            other => other.deserialize_any(visitor),
        }
    }
    fn deserialize_option<V: Visitor<'de>>(self, visitor: V) -> serde_json::Result<V::Value> {
        match self.0 {
            Value::Null => visitor.visit_none(),
            _ => visitor.visit_some(self),
        }
    }
    fn deserialize_seq<V: Visitor<'de>>(self, visitor: V) -> serde_json::Result<V::Value> {
        match self.0 {
            Value::Null => visitor.visit_seq(Items(Vec::new().into_iter())),
            _ => self.deserialize_any(visitor),
        }
    }
    fn deserialize_map<V: Visitor<'de>>(self, visitor: V) -> serde_json::Result<V::Value> {
        match self.0 {
            Value::Null => visitor.visit_map(members(Map::new())),
            _ => self.deserialize_any(visitor),
        }
    }
    fn deserialize_struct<V: Visitor<'de>>(
        self,
        name: &'static str,
        fields: &'static [&'static str],
        visitor: V,
    ) -> serde_json::Result<V::Value> {
        let map = match self.0 {
            Value::Null => Map::new(),
            Value::Object(map) => map,
            other => return other.deserialize_struct(name, &[], NoSeq(visitor)),
        };
        let mut found: Vec<(String, Value)> = Vec::with_capacity(map.len());
        for (key, value) in map {
            let field = fields
                .iter()
                .find(|f| **f == key)
                .or_else(|| fields.iter().find(|f| f.eq_ignore_ascii_case(&key)));
            let key = field.map_or(key, |f| f.to_string());
            found.retain(|(k, _)| *k != key);
            // An unknown member stays, null or not, for a struct that refuses unknown fields.
            if !value.is_null() || field.is_none() {
                found.push((key, value));
            }
        }
        visitor.visit_map(Members(found.into_iter(), None))
    }
    fn deserialize_newtype_struct<V: Visitor<'de>>(
        self,
        _: &'static str,
        visitor: V,
    ) -> serde_json::Result<V::Value> {
        visitor.visit_newtype_struct(self)
    }
    fn deserialize_enum<V: Visitor<'de>>(
        self,
        name: &'static str,
        variants: &'static [&'static str],
        visitor: V,
    ) -> serde_json::Result<V::Value> {
        self.0.deserialize_enum(name, variants, visitor)
    }
    integers! {
        deserialize_i8 deserialize_i16 deserialize_i32 deserialize_i64 deserialize_i128
        deserialize_u8 deserialize_u16 deserialize_u32 deserialize_u64 deserialize_u128
    }
    serde::forward_to_deserialize_any! {
        bool f32 f64 char str string bytes byte_buf unit unit_struct tuple tuple_struct identifier
        ignored_any
    }
}

/// A struct visitor that refuses an array, where serde would read the struct's fields in order.
struct NoSeq<V>(V);
impl<'de, V: Visitor<'de>> Visitor<'de> for NoSeq<V> {
    type Value = V::Value;
    fn expecting(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        self.0.expecting(f)
    }
}

/// A JSON column read as deep as Go's `json.Unmarshal` reads; the database crates' own `Value`
/// readers stop at serde's 128 levels.
pub struct Column(pub Value);
impl rusqlite::types::FromSql for Column {
    fn column_result(value: rusqlite::types::ValueRef<'_>) -> rusqlite::types::FromSqlResult<Self> {
        use rusqlite::types::{FromSqlError, ValueRef};
        match value {
            ValueRef::Text(b) | ValueRef::Blob(b) => {
                from_slice(b).map(Column).map_err(FromSqlError::other)
            }
            other => <Value as rusqlite::types::FromSql>::column_result(other).map(Column),
        }
    }
}
#[cfg(feature = "duckdb")]
impl duckdb::types::FromSql for Column {
    fn column_result(value: duckdb::types::ValueRef<'_>) -> duckdb::types::FromSqlResult<Self> {
        use duckdb::types::{FromSqlError, ValueRef};
        match value {
            ValueRef::Text(b) | ValueRef::Blob(b) => from_slice(b)
                .map(Column)
                .map_err(|e| FromSqlError::Other(Box::new(e))),
            _ => Err(FromSqlError::InvalidType),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::encode;
    use serde_json::{Value, json};

    #[test]
    fn values_read_into_types_as_go_reads_them() {
        #[derive(serde::Deserialize, Debug, PartialEq, Default)]
        #[serde(default, rename_all = "camelCase")]
        struct Page {
            page_size: i64,
            name: Option<String>,
            tags: Vec<String>,
        }
        let read = |v: Value| super::from_value::<Page>(v);
        assert_eq!(read(Value::Null).unwrap(), Page::default());
        assert!(read(json!([1, "x", []])).is_err());
        let page = read(json!({"PAGESIZE": 3, "pageSize": 5, "Name": null, "tags": null}));
        assert_eq!(
            page.unwrap(),
            Page {
                page_size: 5,
                ..Page::default()
            }
        );
        assert_eq!(read(json!({"pageSize": -0.0})).unwrap().page_size, 0);
        assert_eq!(
            super::from_value::<Vec<i64>>(json!([1, 2])).unwrap(),
            [1, 2]
        );
        assert_eq!(
            super::from_value::<Value>(json!({"a": null})).unwrap(),
            json!({"a": null})
        );
        #[derive(serde::Deserialize, Debug)]
        #[serde(deny_unknown_fields)]
        #[allow(dead_code)]
        struct Strict {
            a: Option<i64>,
        }
        assert!(super::from_value::<Strict>(json!({"A": null})).is_ok());
        assert!(super::from_value::<Strict>(json!({"b": null})).is_err());
    }

    #[test]
    fn values_nest_as_deep_as_go_reads() {
        let nested = |n: usize| format!("{}1{}", "[".repeat(n), "]".repeat(n));
        let deep = std::thread::Builder::new()
            .stack_size(crate::STACK)
            .spawn(move || {
                let value: Value = super::from_str(&nested(10000)).unwrap();
                assert_eq!(encode(&value).unwrap(), nested(10000).into_bytes());
                assert!(super::from_str::<Value>(&nested(10001)).is_err());
                assert!(super::from_str::<Value>(r#"["[[[[", {"a": "]]]]"}]"#).is_ok());
            });
        deep.unwrap().join().unwrap();
        assert!(super::within_depth(
            format!("{} {}", nested(3), "[".repeat(20000)).as_bytes()
        ));
    }

    fn text<T: serde::Serialize>(value: T) -> String {
        String::from_utf8(encode(&value).unwrap()).unwrap()
    }

    #[test]
    fn floats_follow_go() {
        for (value, expected) in [
            (1.0, "1"),
            (-0.0, "-0"),
            (0.0, "0"),
            (1.5, "1.5"),
            (100.0, "100"),
            (1e20, "100000000000000000000"),
            (1e21, "1e+21"),
            (1.5e300, "1.5e+300"),
            (0.000001, "0.000001"),
            (0.0000001, "1e-7"),
            (1.5e-7, "1.5e-7"),
            (1e-10, "1e-10"),
            (-2.5e-9, "-2.5e-9"),
            (1234567.125, "1234567.125"),
            (0.1 + 0.2, "0.30000000000000004"),
        ] {
            assert_eq!(text(value), expected);
        }
        assert_eq!(text(1.0_f32), "1");
        assert_eq!(text(0.1_f32), "0.1");
        assert_eq!(text(1e-7_f32), "1e-7");
        assert_eq!(text(f64::NAN), "null");
        assert_eq!(text(json!({"a":[1.0,2,3.25]})), r#"{"a":[1,2,3.25]}"#);
    }

    #[test]
    fn keys_follow_go() {
        let mut row = json!({"b":1,"x":2,"a":3,"y":4});
        super::order(&mut row, &["a", "missing", "b"]);
        assert_eq!(text(&row), r#"{"a":3,"b":1,"x":2,"y":4}"#);
        assert_eq!(
            text(super::sorted(json!({"z":1,"a":{"y":1,"b":2}}))),
            r#"{"a":{"y":1,"b":2},"z":1}"#
        );
        assert_eq!(
            text(super::sorted_all(
                json!({"z":[{"y":1,"b":2}],"a":{"y":1,"b":2}})
            )),
            r#"{"a":{"b":2,"y":1},"z":[{"b":2,"y":1}]}"#
        );
    }

    #[test]
    fn strings_follow_go() {
        assert_eq!(text("<a&b>"), r#""\u003ca\u0026b\u003e""#);
        assert_eq!(text("a\u{2028}b\u{2029}"), r#""a\u2028b\u2029""#);
        assert_eq!(text("é\"\n\u{1}"), r#""é\"\n\u0001""#);
        assert_eq!(text(json!({"<k>":"v"})), r#"{"\u003ck\u003e":"v"}"#);
    }
}
