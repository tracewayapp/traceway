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
    use serde_json::{Value, json};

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
    fn strings_follow_go() {
        assert_eq!(text("<a&b>"), r#""\u003ca\u0026b\u003e""#);
        assert_eq!(text("a\u{2028}b\u{2029}"), r#""a\u2028b\u2029""#);
        assert_eq!(text("é\"\n\u{1}"), r#""é\"\n\u0001""#);
        assert_eq!(text(json!({"<k>":"v"})), r#"{"\u003ck\u003e":"v"}"#);
    }
}

/// Go's decoder nests values up to 10000 deep, where serde_json stops at 128.
const MAX_DEPTH: usize = 10000;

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
