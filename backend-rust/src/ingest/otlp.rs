//! Reading OTLP. JSON is turned into the protobuf encoding, so that there is one way to read it.
//! The mapping is protobuf's, except that ids are hexadecimal:
//! <https://opentelemetry.io/docs/specs/otlp/#json-protobuf-encoding>.

use std::{borrow::Cow, fmt};

use base64::{
    Engine, alphabet,
    engine::{DecodePaddingMode, GeneralPurpose, GeneralPurposeConfig},
};
use prost::encoding::{
    DecodeContext, WireType, decode_key, decode_varint, encode_key, encode_varint, skip_field,
};
use serde::de::{DeserializeSeed, Deserializer, Error, IgnoredAny, MapAccess, SeqAccess, Visitor};

use crate::{
    error::{Result, err, internal},
    models::otlp,
};

pub struct Message(pub &'static [Field]);

pub struct Field {
    number: u32,
    /// As the .proto file has it.
    name: &'static str,
    kind: Kind,
    repeated: bool,
}

pub enum Kind {
    Bool,
    Bytes,
    Double,
    Enum(&'static [(&'static str, i32)]),
    Fixed32,
    Fixed64,
    /// Bytes that JSON has as hexadecimal digits.
    Id,
    Int32,
    Int64,
    Message(&'static Message),
    Sfixed64,
    Sint32,
    String,
    Uint32,
    Uint64,
}

pub const fn one(number: u32, name: &'static str, kind: Kind) -> Field {
    Field {
        number,
        name,
        kind,
        repeated: false,
    }
}

pub const fn many(number: u32, name: &'static str, kind: Kind) -> Field {
    Field {
        number,
        name,
        kind,
        repeated: true,
    }
}

pub fn decode<T: prost::Message + Default>(
    message: &'static Message,
    data: &[u8],
    protobuf: bool,
) -> Result<T> {
    T::decode(&*encoded(message, data, protobuf)?).map_err(invalid)
}

/// The protobuf encoding of a request that is not too long to be read.
pub fn encoded<'a>(
    message: &'static Message,
    data: &'a [u8],
    protobuf: bool,
) -> Result<Cow<'a, [u8]>> {
    let data = if protobuf {
        Cow::Borrowed(data)
    } else {
        let data = to_protobuf(message, data);
        Cow::Owned(data.map_err(|e| err(400, &format!("Invalid OTLP JSON: {e}")))?)
    };
    let is_small = data.len() < SMALL;
    if !is_small
        && message
            .fields(&data, 0)
            .is_some_and(|fields| fields > MAX_FIELDS)
    {
        return Err(err(413, "request holds too many items"));
    }
    Ok(data)
}

/// Reads a request where it is. `Sent` is prost's type for it, which explains what cannot be read.
pub fn read<'a, T: otlp::Message<'a>, Sent: prost::Message + Default>(
    data: &'a [u8],
) -> Result<(T, bool)> {
    otlp::read(data).map_err(|_| match Sent::decode(data) {
        Err(error) => invalid(error),
        Ok(_) => internal("prost reads a request that this server does not"),
    })
}

/// The same request as prost writes it.
pub fn rewritten<Sent: prost::Message + Default>(data: &[u8]) -> Result<Vec<u8>> {
    Ok(Sent::decode(data).map_err(invalid)?.encode_to_vec())
}

fn invalid(error: prost::DecodeError) -> crate::Error {
    err(400, &format!("Invalid OTLP: {error}"))
}

/// How many fields the items of the lists in a request may have, set or not. Each takes about 20 bytes
/// of memory, and an empty item only two of the request.
const MAX_FIELDS: usize = 16 << 20;

/// A request under this many bytes cannot hold that many: a span has 16.
const SMALL: usize = 2 << 20;

/// The depth at which prost gives up.
const MAX_DEPTH: usize = 100;

/// The protobuf encoding of the JSON document `data`.
fn to_protobuf(message: &'static Message, data: &[u8]) -> serde_json::Result<Vec<u8>> {
    crate::json::repairing(data, |data| {
        let mut out = Vec::with_capacity(data.len() / 2);
        let mut document = serde_json::Deserializer::from_slice(data);
        let object = Object {
            message,
            out: &mut out,
        };
        object.deserialize(&mut document)?;
        document.end()?;
        Ok(out)
    })
}

impl Message {
    /// The fields of all the list items in `data`, or nothing when it is no such message, which
    /// decoding it explains.
    fn fields(&self, mut data: &[u8], depth: usize) -> Option<usize> {
        let mut fields = 0;
        while !data.is_empty() && fields <= MAX_FIELDS {
            let (number, wire) = decode_key(&mut data).ok()?;
            let field = self.0.iter().find(|field| field.number == number);
            let Some((field, Kind::Message(message))) = field.map(|field| (field, &field.kind))
            else {
                skip_field(wire, number, &mut data, DecodeContext::default()).ok()?;
                continue;
            };
            if wire != WireType::LengthDelimited || depth == MAX_DEPTH {
                return None;
            }
            let size = usize::try_from(decode_varint(&mut data).ok()?).ok()?;
            let (inner, rest) = data.split_at_checked(size)?;
            if field.repeated {
                fields += message.0.len();
            }
            fields += message.fields(inner, depth + 1)?;
            data = rest;
        }
        Some(fields)
    }

    /// The field `name` stands for, which is its name in the .proto file or that in camel case.
    fn field(&self, name: &str) -> Option<&'static Field> {
        self.0
            .iter()
            .find(|field| field.name == name || is_camel_case(name, field.name))
    }
}

fn is_camel_case(name: &str, snake: &str) -> bool {
    let mut letters = name.bytes();
    let mut capital = false;
    for letter in snake.bytes() {
        if letter == b'_' {
            capital = true;
            continue;
        }
        let expected = if std::mem::take(&mut capital) {
            letter.to_ascii_uppercase()
        } else {
            letter
        };
        if letters.next() != Some(expected) {
            return false;
        }
    }
    letters.next().is_none()
}

struct Object<'a> {
    message: &'static Message,
    out: &'a mut Vec<u8>,
}

impl<'de> DeserializeSeed<'de> for Object<'_> {
    type Value = ();

    fn deserialize<D: Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> std::result::Result<(), D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for Object<'_> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str("an object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut members: A) -> std::result::Result<(), A::Error> {
        while let Some(name) = members.next_key::<Cow<str>>()? {
            match self.message.field(&name) {
                Some(field) => members.next_value_seed(Member {
                    field,
                    out: self.out,
                })?,
                None => {
                    members.next_value::<IgnoredAny>()?;
                }
            }
        }
        Ok(())
    }
}

/// What an object has for `field`: a value, a list of them, or null for nothing.
struct Member<'a> {
    field: &'static Field,
    out: &'a mut Vec<u8>,
}

impl<'de> DeserializeSeed<'de> for Member<'_> {
    type Value = ();

    fn deserialize<D: Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> std::result::Result<(), D::Error> {
        deserializer.deserialize_option(self)
    }
}

impl<'de> Visitor<'de> for Member<'_> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
        write!(f, "a list for {}", self.field.name)
    }

    fn visit_none<E>(self) -> std::result::Result<(), E> {
        Ok(())
    }

    fn visit_unit<E>(self) -> std::result::Result<(), E> {
        Ok(())
    }

    fn visit_some<D: Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> std::result::Result<(), D::Error> {
        if self.field.repeated {
            return deserializer.deserialize_seq(self);
        }
        Item {
            field: self.field,
            out: self.out,
        }
        .deserialize(deserializer)
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut items: A) -> std::result::Result<(), A::Error> {
        while items
            .next_element_seed(Item {
                field: self.field,
                out: self.out,
            })?
            .is_some()
        {}
        Ok(())
    }
}

/// One value of `field`.
struct Item<'a> {
    field: &'static Field,
    out: &'a mut Vec<u8>,
}

impl<'de> DeserializeSeed<'de> for Item<'_> {
    type Value = ();

    fn deserialize<D: Deserializer<'de>>(
        self,
        deserializer: D,
    ) -> std::result::Result<(), D::Error> {
        if let Kind::Message(message) = self.field.kind {
            let mut inner = vec![];
            Object {
                message,
                out: &mut inner,
            }
            .deserialize(deserializer)?;
            self.bytes(&inner);
            return Ok(());
        }
        deserializer.deserialize_any(self)
    }
}

impl Item<'_> {
    fn varint(self, value: u64) {
        encode_key(self.field.number, WireType::Varint, self.out);
        encode_varint(value, self.out);
    }

    fn fixed32(self, value: u32) {
        encode_key(self.field.number, WireType::ThirtyTwoBit, self.out);
        self.out.extend(value.to_le_bytes());
    }

    fn fixed64(self, value: [u8; 8]) {
        encode_key(self.field.number, WireType::SixtyFourBit, self.out);
        self.out.extend(value);
    }

    fn bytes(self, value: &[u8]) {
        encode_key(self.field.number, WireType::LengthDelimited, self.out);
        encode_varint(value.len() as u64, self.out);
        self.out.extend_from_slice(value);
    }

    fn integer<E: Error>(self, value: i128) -> std::result::Result<(), E> {
        let outside = |_| E::custom(format!("{value} is out of range for {}", self.field.name));
        match self.field.kind {
            Kind::Double => self.fixed64((value as f64).to_le_bytes()),
            // Protobuf extends the sign of a 32 bit integer to 64 bits.
            Kind::Int32 | Kind::Enum(_) => {
                let value = i32::try_from(value).map_err(outside)?;
                self.varint(i64::from(value) as u64);
            }
            Kind::Int64 => self.varint(i64::try_from(value).map_err(outside)? as u64),
            Kind::Sint32 => {
                let value = i32::try_from(value).map_err(outside)?;
                self.varint(u64::from((value << 1 ^ value >> 31) as u32));
            }
            Kind::Sfixed64 => self.fixed64(i64::try_from(value).map_err(outside)?.to_le_bytes()),
            Kind::Uint32 => self.varint(u32::try_from(value).map_err(outside)?.into()),
            Kind::Uint64 => self.varint(u64::try_from(value).map_err(outside)?),
            Kind::Fixed32 => self.fixed32(u32::try_from(value).map_err(outside)?),
            Kind::Fixed64 => self.fixed64(u64::try_from(value).map_err(outside)?.to_le_bytes()),
            _ => return Err(E::custom(format!("{} is not a number", self.field.name))),
        }
        Ok(())
    }

    fn float<E: Error>(self, value: f64) -> std::result::Result<(), E> {
        if matches!(self.field.kind, Kind::Double) {
            self.fixed64(value.to_le_bytes());
            return Ok(());
        }
        if value.fract() != 0.0 {
            let message = format!("{value} is not a whole number, as {} is", self.field.name);
            return Err(E::custom(message));
        }
        self.integer(value as i128)
    }

    /// Protobuf writes 64 bit integers as strings, and has names for the floats JSON does not know.
    fn quoted_number<E: Error>(self, text: &str) -> std::result::Result<(), E> {
        if let Ok(value) = text.parse() {
            return self.integer(value);
        }
        let value = match (text, &self.field.kind) {
            ("NaN", Kind::Double) => f64::NAN,
            ("Infinity", Kind::Double) => f64::INFINITY,
            ("-Infinity", Kind::Double) => f64::NEG_INFINITY,
            _ => text
                .parse()
                .ok()
                .filter(|value: &f64| value.is_finite())
                .ok_or_else(|| E::custom(format!("{} is not a number", self.field.name)))?,
        };
        self.float(value)
    }
}

impl<'de> Visitor<'de> for Item<'_> {
    type Value = ();

    fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
        let what = match self.field.kind {
            Kind::Bool => "true or false",
            Kind::Bytes => "base64",
            Kind::Id => "hexadecimal digits",
            Kind::String => "a string",
            Kind::Message(_) => "an object",
            _ => "a number",
        };
        write!(f, "{what} for {}", self.field.name)
    }

    fn visit_bool<E: Error>(self, value: bool) -> std::result::Result<(), E> {
        if !matches!(self.field.kind, Kind::Bool) {
            return Err(E::invalid_type(serde::de::Unexpected::Bool(value), &self));
        }
        self.varint(value.into());
        Ok(())
    }

    fn visit_u64<E: Error>(self, value: u64) -> std::result::Result<(), E> {
        self.integer(value.into())
    }

    fn visit_i64<E: Error>(self, value: i64) -> std::result::Result<(), E> {
        self.integer(value.into())
    }

    fn visit_f64<E: Error>(self, value: f64) -> std::result::Result<(), E> {
        self.float(value)
    }

    fn visit_str<E: Error>(self, value: &str) -> std::result::Result<(), E> {
        let invalid = || E::invalid_value(serde::de::Unexpected::Str(value), &self);
        match self.field.kind {
            Kind::String => self.bytes(value.as_bytes()),
            Kind::Bytes => {
                let decoded = base64(value).ok_or_else(invalid)?;
                self.bytes(&decoded);
            }
            Kind::Id => {
                let id = hex::decode(value).map_err(|_| invalid())?;
                self.bytes(&id);
            }
            // A name this version does not know is left out, as an unknown field is.
            Kind::Enum(names) => {
                if let Some((_, number)) = names.iter().find(|(name, _)| *name == value) {
                    self.integer((*number).into())?;
                }
            }
            Kind::Bool => return Err(invalid()),
            _ => self.quoted_number(value)?,
        }
        Ok(())
    }
}

/// Either alphabet of base64, padded or not.
fn base64(text: &str) -> Option<Vec<u8>> {
    let alphabet = if text.contains(['-', '_']) {
        &alphabet::URL_SAFE
    } else {
        &alphabet::STANDARD
    };
    let config = GeneralPurposeConfig::new()
        .with_decode_allow_trailing_bits(true)
        .with_decode_padding_mode(DecodePaddingMode::Indifferent);
    GeneralPurpose::new(alphabet, config).decode(text).ok()
}

#[cfg(test)]
mod tests {
    use opentelemetry_proto::tonic::{
        collector::{
            logs::v1::ExportLogsServiceRequest, metrics::v1::ExportMetricsServiceRequest,
            trace::v1::ExportTraceServiceRequest,
        },
        common::v1::any_value::Value,
        metrics::v1::metric::Data,
        trace::v1::Span,
    };
    use prost::Message as _;

    use super::*;
    use crate::ingest::schema;

    fn span(members: &str) -> serde_json::Result<Span> {
        let body = format!(
            r#"{{"resourceSpans":[{{"scopeSpans":[{{"spans":[{{"traceId":"1234567890abcdef1234567890abcdef","spanId":"0000000000000001",{members}}}]}}]}}]}}"#
        );
        let encoded = to_protobuf(&schema::TRACES_REQUEST, body.as_bytes())?;
        let mut request = ExportTraceServiceRequest::decode(&encoded[..]).unwrap();
        Ok(request.resource_spans[0].scope_spans[0].spans.remove(0))
    }

    fn value(member: &str) -> serde_json::Result<Value> {
        let text = format!(r#""attributes":[{{"key":"a","value":{{{member}}}}}]"#);
        let mut span = span(&text)?;
        Ok(span.attributes.remove(0).value.unwrap().value.unwrap())
    }

    #[test]
    fn a_time_is_a_number_or_a_string() {
        for (member, start) in [
            (r#""startTimeUnixNano":"5""#, 5),
            (r#""start_time_unix_nano":5"#, 5),
            (r#""startTimeUnixNano":5.0"#, 5),
            (r#""startTimeUnixNano":"1.5e18""#, 1_500_000_000_000_000_000),
            (
                r#""startTimeUnixNano":null,"name":null,"attributes":null"#,
                0,
            ),
            (r#""unknown":[1e3,{"a":"\n"}]"#, 0),
        ] {
            let read = span(member).unwrap_or_else(|e| panic!("{member}: {e}"));
            assert_eq!(read.start_time_unix_nano, start, "{member}");
            assert_eq!(read.span_id, [0, 0, 0, 0, 0, 0, 0, 1]);
        }
    }

    #[test]
    fn an_enum_is_a_number_or_a_name() {
        for (kind, number) in [("2", 2), (r#""SPAN_KIND_SERVER""#, 2), (r#""NEW_KIND""#, 0)] {
            assert_eq!(span(&format!(r#""kind":{kind}"#)).unwrap().kind, number);
        }
    }

    #[test]
    fn values_keep_their_type() {
        for (member, expected) in [
            (
                r#""doubleValue":"-Infinity""#,
                Value::DoubleValue(f64::NEG_INFINITY),
            ),
            (r#""doubleValue":"1.5""#, Value::DoubleValue(1.5)),
            (r#""doubleValue":3"#, Value::DoubleValue(3.0)),
            (r#""intValue":-7"#, Value::IntValue(-7)),
            (
                r#""intValue":"-9223372036854775808""#,
                Value::IntValue(i64::MIN),
            ),
            (r#""bytesValue":"aGk""#, Value::BytesValue(b"hi".to_vec())),
            (
                r#""bytesValue":"-_8=""#,
                Value::BytesValue(vec![0xfb, 0xff]),
            ),
            (r#""boolValue":false"#, Value::BoolValue(false)),
            (
                r#""stringValue":"\ud83d\ude00\u0000""#,
                Value::StringValue("\u{1f600}\0".into()),
            ),
            (
                r#""stringValue":"cut \ud83d""#,
                Value::StringValue("cut \u{fffd}".into()),
            ),
        ] {
            assert_eq!(value(member).unwrap(), expected, "{member}");
        }
    }

    #[test]
    fn what_does_not_fit_its_field_is_refused() {
        for member in [
            r#""intValue":1.5"#,
            r#""intValue":"9223372036854775808""#,
            r#""boolValue":"true""#,
            r#""stringValue":1"#,
            r#""doubleValue":"one""#,
            r#""bytesValue":"~""#,
        ] {
            assert!(value(member).is_err(), "{member}");
        }
        for body in ["", "{", "{}x", "[]", "null", r#"{"resourceSpans":{}}"#] {
            let read = to_protobuf(&schema::TRACES_REQUEST, body.as_bytes());
            assert!(read.is_err(), "{body}");
        }
        assert!(span(r#""parentSpanId":"xyz""#).is_err());
    }

    #[test]
    fn a_small_request_cannot_fill_the_memory() {
        let field = |number, inner: &[u8]| {
            let mut data = vec![];
            encode_key(number, WireType::LengthDelimited, &mut data);
            encode_varint(inner.len() as u64, &mut data);
            data.extend(inner);
            data
        };
        let spans = |count| field(1, &field(2, &[0x12, 0].repeat(count)));
        let fields = |data: &[u8]| schema::TRACES_REQUEST.fields(data, 0);
        assert!(fields(&spans(10)).is_some_and(|fields| fields < 1000));
        let bomb = spans(2 << 20);
        let read = decode::<ExportTraceServiceRequest>(&schema::TRACES_REQUEST, &bomb, true);
        assert_eq!(read.unwrap_err().status(), 413);
    }

    #[test]
    fn a_histogram_arrives_whole() {
        let body = br#"{"resourceMetrics":[{"scopeMetrics":[{"metrics":[{"name":"h","histogram":{
            "dataPoints":[{"count":"3","sum":5.5,"bucketCounts":["1",2,3.0],"explicitBounds":[1,"2.5"],"attributes":null,
                "exemplars":[{"asInt":"4","traceId":"1234567890abcdef1234567890abcdef"}]}],
            "aggregationTemporality":"AGGREGATION_TEMPORALITY_DELTA"}}]}]}]}"#;
        let encoded = to_protobuf(&schema::METRICS_REQUEST, body).unwrap();
        let request = ExportMetricsServiceRequest::decode(&encoded[..]).unwrap();
        let metric = &request.resource_metrics[0].scope_metrics[0].metrics[0];
        let Some(Data::Histogram(histogram)) = &metric.data else {
            panic!("no histogram");
        };
        let point = &histogram.data_points[0];
        assert_eq!(histogram.aggregation_temporality, 1);
        assert_eq!((point.count, point.sum, point.min), (3, Some(5.5), None));
        assert_eq!(point.bucket_counts, [1, 2, 3]);
        assert_eq!(point.explicit_bounds, [1.0, 2.5]);
        assert_eq!(point.exemplars[0].trace_id.len(), 16);
    }

    /// A request with any of the fields of `message`, now and then in no order, twice, or broken.
    fn random(message: &Message, depth: usize, random: &mut impl FnMut(usize) -> usize) -> Vec<u8> {
        let mut out = vec![];
        for _ in 0..random(3) + 1 {
            let start = random(40).saturating_sub(30);
            for field in message.0.iter().skip(start) {
                if random(3) == 0 {
                    continue;
                }
                let number = field.number + u32::from(random(400) == 0) * 40;
                match &field.kind {
                    Kind::Message(_) if depth == 0 => {}
                    Kind::Message(inner) => {
                        let inner = self::random(inner, depth - 1, random);
                        encode_key(number, WireType::LengthDelimited, &mut out);
                        encode_varint(inner.len() as u64, &mut out);
                        out.extend(inner);
                    }
                    Kind::String | Kind::Bytes | Kind::Id => {
                        encode_key(number, WireType::LengthDelimited, &mut out);
                        let text = ["", "a", "\u{e9}", "sixteen bytes..."][random(4)];
                        encode_varint(text.len() as u64, &mut out);
                        out.extend(text.bytes());
                        if random(500) == 0 {
                            out.pop();
                            out.push(0xff);
                        }
                    }
                    Kind::Double | Kind::Fixed64 | Kind::Sfixed64 => {
                        encode_key(number, WireType::SixtyFourBit, &mut out);
                        out.extend([0, random(2) as u8, 0, 0, 0, 0, 0, 0]);
                    }
                    Kind::Fixed32 => {
                        encode_key(number, WireType::ThirtyTwoBit, &mut out);
                        out.extend([random(2) as u8, 0, 0, 0]);
                    }
                    _ => {
                        encode_key(number, WireType::Varint, &mut out);
                        let most = if random(50) == 0 { u64::MAX } else { 300 };
                        let value = [0, 1, 2, most][random(4)];
                        encode_varint(value, &mut out);
                        // Longer than it has to be.
                        if random(100) == 0 && value != u64::MAX {
                            *out.last_mut().unwrap() |= 0x80;
                            out.push(0);
                        }
                    }
                }
            }
            if random(3) > 0 {
                break;
            }
        }
        if random(200) == 0 {
            out.pop();
        }
        out
    }

    /// Reads requests with prost and with `read`, which tells whether they are as prost writes them.
    fn agree<Sent: prost::Message + Default + fmt::Debug>(
        message: &'static Message,
        read: impl Fn(&[u8]) -> Option<bool>,
    ) {
        let mut valid = 0;
        for seed in 1..=4000 {
            let mut state: u64 = seed;
            let data = random(message, 6, &mut |most| {
                state ^= state << 13;
                state ^= state >> 7;
                state ^= state << 17;
                (state >> 20) as usize % most
            });
            let sent = Sent::decode(&*data);
            let canonical = read(&data);
            assert_eq!(sent.is_ok(), canonical.is_some(), "{seed}: {sent:?}");
            let Ok(sent) = sent else { continue };
            valid += 1;
            let again = sent.encode_to_vec();
            assert!(read(&again).is_some());
            // Only of spans it matters.
            if message.0[0].name == "resource_spans" {
                assert_eq!(canonical, Some(again == data), "{seed}: {sent:?}");
                assert_eq!(read(&again), Some(true), "{seed}: {sent:?}");
            }
        }
        assert!((400..3900).contains(&valid), "{valid}");
    }

    fn one_by_one(data: &[u8]) -> Option<Vec<otlp::LogRecord<'_>>> {
        let (outline, _) = otlp::read::<otlp::LogsOutline>(data).ok()?;
        let mut record = otlp::LogRecord::default();
        let mut records = vec![];
        for group in outline.resource_logs.iter().flat_map(|r| &r.scope_logs) {
            for sent in &group.log_records {
                otlp::read_record(sent, &mut record).ok()?;
                records.push(record.clone());
            }
        }
        Some(records)
    }

    #[test]
    fn what_is_read_in_place_is_what_prost_reads() {
        agree::<ExportTraceServiceRequest>(&schema::TRACES_REQUEST, |data| {
            Some(otlp::read::<otlp::TracesRequest>(data).ok()?.1)
        });
        agree::<ExportLogsServiceRequest>(&schema::LOGS_REQUEST, |data| {
            let whole = otlp::read::<otlp::LogsRequest>(data).ok();
            let records = whole.iter().flat_map(|(request, _)| {
                let groups = request.resource_logs.iter().flat_map(|r| &r.scope_logs);
                groups.flat_map(|group| &group.log_records).cloned()
            });
            let records: Vec<_> = records.collect();
            assert_eq!(one_by_one(data), whole.is_some().then_some(records));
            Some(whole?.1)
        });
        agree::<ExportMetricsServiceRequest>(&schema::METRICS_REQUEST, |data| {
            Some(otlp::read::<otlp::MetricsRequest>(data).ok()?.1)
        });
    }
}
