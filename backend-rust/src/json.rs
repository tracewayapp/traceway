//! Reading JSON that programs we do not control wrote, and writing JSON whose bytes are kept.

use std::io::{self, Write};

use serde::{Deserialize, Deserializer, Serialize, de::DeserializeOwned};
use serde_json::{
    Map, Value,
    ser::{CompactFormatter, Formatter, Serializer},
};

/// For a field that clients also send as `null`: a Go program writes an empty list that way.
pub fn or_default<'de, D, T>(deserializer: D) -> Result<T, D::Error>
where
    D: Deserializer<'de>,
    T: Deserialize<'de> + Default,
{
    Option::deserialize(deserializer).map(Option::unwrap_or_default)
}

/// Reads an object, such as the settings of a monitor or a channel, in which a `null` member is one
/// that was left out.
pub fn object<T: DeserializeOwned>(value: &Value) -> serde_json::Result<T> {
    let mut members = Map::<String, Value>::deserialize(value)?;
    members.retain(|_, value| !value.is_null());
    serde_json::from_value(Value::Object(members))
}

/// The same for settings that may be left out altogether.
pub fn object_or_default<T: DeserializeOwned + Default>(value: &Value) -> serde_json::Result<T> {
    if value.is_null() {
        return Ok(T::default());
    }
    object(value)
}

/// Reads what an SDK recorded. A script can cut a string through the middle of an emoji, and JSON
/// has no way to write half of one, so what cannot be text becomes U+FFFD instead of costing the
/// whole upload.
pub fn from_client<T: DeserializeOwned>(data: &[u8]) -> serde_json::Result<T> {
    repairing(data, |data| serde_json::from_slice(data))
}

pub fn repairing<T>(
    data: &[u8],
    read: impl Fn(&[u8]) -> serde_json::Result<T>,
) -> serde_json::Result<T> {
    read(data).or_else(|error| match repaired(data) {
        Some(repaired) => read(&repaired),
        None => Err(error),
    })
}

/// `data` with invalid UTF-8 and unpaired surrogate escapes replaced, if it has any.
fn repaired(data: &[u8]) -> Option<Vec<u8>> {
    let text = String::from_utf8_lossy(data);
    let bytes = text.as_bytes();
    let surrogate = |at: usize| {
        let digits = text.get(at..at + 6)?.strip_prefix("\\u")?;
        let unit = u16::from_str_radix(digits, 16).ok()?;
        (0xd800..0xe000).contains(&unit).then_some(unit)
    };
    let mut out = Vec::with_capacity(bytes.len());
    let mut at = 0;
    while let Some(escape) = text[at..].find('\\').map(|found| at + found) {
        out.extend_from_slice(&bytes[at..escape]);
        let next = surrogate(escape + 6);
        at = match surrogate(escape) {
            Some(0xd800..0xdc00) if matches!(next, Some(0xdc00..)) => {
                out.extend_from_slice(&bytes[escape..escape + 12]);
                escape + 12
            }
            Some(_) => {
                out.extend_from_slice(b"\\ufffd");
                escape + 6
            }
            None => {
                let end = (escape + 1..=text.len()).find(|end| {
                    *end > escape + 1 && text.is_char_boundary(*end) || *end == text.len()
                })?;
                out.extend_from_slice(&bytes[escape..end]);
                end
            }
        };
    }
    out.extend_from_slice(&bytes[at..]);
    (out != data).then_some(out)
}

/// The one spelling of a value that is stored next to rows the Go server writes, or hashed and
/// compared with what a client got from it: whole floats without a fraction, and `<`, `>` and `&`
/// escaped.
pub fn canonical<T: Serialize>(value: &T) -> serde_json::Result<String> {
    let mut text = Vec::with_capacity(128);
    value.serialize(&mut Serializer::with_formatter(&mut text, Canonical))?;
    String::from_utf8(text).map_err(serde::ser::Error::custom)
}

struct Canonical;

impl Canonical {
    fn float(
        writer: &mut (impl Write + ?Sized),
        plain: String,
        scientific: String,
    ) -> io::Result<()> {
        match scientific.split_once('e') {
            Some((digits, power)) => match power.parse() {
                Ok(-6..21) => writer.write_all(plain.as_bytes()),
                Ok(power @ ..-6) => write!(writer, "{digits}e{power}"),
                _ => write!(writer, "{digits}e+{power}"),
            },
            None => writer.write_all(plain.as_bytes()),
        }
    }
}

impl Formatter for Canonical {
    fn write_f32<W: ?Sized + Write>(&mut self, writer: &mut W, value: f32) -> io::Result<()> {
        Self::float(writer, format!("{value}"), format!("{value:e}"))
    }

    fn write_f64<W: ?Sized + Write>(&mut self, writer: &mut W, value: f64) -> io::Result<()> {
        Self::float(writer, format!("{value}"), format!("{value:e}"))
    }

    fn write_string_fragment<W: ?Sized + Write>(
        &mut self,
        writer: &mut W,
        fragment: &str,
    ) -> io::Result<()> {
        let mut rest = fragment;
        while let Some(at) = rest.find(['<', '>', '&', '\u{2028}', '\u{2029}']) {
            let (plain, special) = rest.split_at(at);
            CompactFormatter.write_string_fragment(writer, plain)?;
            let mut chars = special.chars();
            if let Some(special) = chars.next() {
                write!(writer, "\\u{:04x}", u32::from(special))?;
            }
            rest = chars.as_str();
        }
        CompactFormatter.write_string_fragment(writer, rest)
    }
}

/// Whether two documents say the same: 1 and 1.0 are one number.
pub fn same(a: &Value, b: &Value) -> bool {
    match (a, b) {
        (Value::Number(a), Value::Number(b)) => a.as_f64() == b.as_f64(),
        (Value::Array(a), Value::Array(b)) => {
            a.len() == b.len() && a.iter().zip(b).all(|(a, b)| same(a, b))
        }
        (Value::Object(a), Value::Object(b)) => {
            a.len() == b.len()
                && a.iter()
                    .all(|(key, a)| b.get(key).is_some_and(|b| same(a, b)))
        }
        _ => a == b,
    }
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    #[test]
    fn half_an_emoji_does_not_cost_the_upload() {
        let read = |text: &[u8]| from_client::<Value>(text).unwrap();
        assert_eq!(read(br#"{"a":"x\ud83d"}"#), json!({"a": "x\u{fffd}"}));
        assert_eq!(
            read(br#"["\udc00\ud83d\ude00\\ud83d"]"#),
            json!(["\u{fffd}😀\\ud83d"])
        );
        assert_eq!(read(b"[\"\xff\"]"), json!(["\u{fffd}"]));
        assert!(from_client::<Value>(br#"{"a":"\ud83d""#).is_err());
        assert!(from_client::<Value>(b"[\"\\").is_err());
        assert!(from_client::<Value>("[\"\\é\"]".as_bytes()).is_err());
    }

    #[test]
    fn null_is_nothing_to_say() {
        #[derive(Deserialize)]
        struct Page {
            #[serde(default, deserialize_with = "or_default")]
            tags: Vec<String>,
        }
        let tags = |value| serde_json::from_value::<Page>(value).map(|page| page.tags);
        assert!(tags(json!({"tags": null})).unwrap().is_empty());
        assert!(tags(json!({})).unwrap().is_empty());
        assert!(tags(json!({"tags": "x"})).is_err());
    }

    #[test]
    fn canonical_json_has_one_spelling() {
        let value = json!({"a": 1.0, "b": 1e21, "c": 1e-7, "d": 0.000001, "e": "<a&b>\n"});
        assert_eq!(
            canonical(&value).unwrap(),
            r#"{"a":1,"b":1e+21,"c":1e-7,"d":0.000001,"e":"\u003ca\u0026b\u003e\n"}"#
        );
    }
}
