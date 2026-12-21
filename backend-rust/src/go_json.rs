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
}

#[cfg(test)]
mod tests {
    use super::encode;
    use serde_json::json;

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
