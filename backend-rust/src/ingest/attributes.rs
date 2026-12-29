//! OpenTelemetry's attributes, ids and times as the columns hold them.

use std::{borrow::Cow, collections::BTreeMap};

use base64::{Engine, engine::general_purpose::STANDARD};
use chrono::{DateTime, Utc};
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    db::telemetry::{Map, new_id, sort},
    json::canonical,
    models::otlp::{AnyValue, KeyValue, Value as Field},
    time::stamp,
};

const DEBUG_IDS: &str = "traceway.debug_ids";
const SESSION: &str = "session.id";
/// The tag with the name of a point's server.
const SERVER: &str = "server_name";

/// The spelling the session lookups compare with, whatever the SDK wrote.
fn canonical_id(id: &mut String) {
    if let Some(spelled) = canonical_spelling(id) {
        *id = spelled;
    }
}

fn canonical_spelling(id: &str) -> Option<String> {
    let spelled = Uuid::parse_str(id).ok()?.to_string();
    (spelled != id).then_some(spelled)
}

/// Collects attributes, among which a session has its one spelling.
fn map<'a>(entries: Vec<(&'a str, Cow<'a, str>)>) -> Map<'a> {
    let mut map = Map::new(entries);
    spell_session(&mut map);
    map
}

fn spell_session(map: &mut Map) {
    if let Some(session) = map.get_mut(SESSION)
        && let Some(spelled) = canonical_spelling(session)
    {
        *session = spelled.into();
    }
}

pub fn text<'a>(value: &AnyValue<'a>) -> Cow<'a, str> {
    if let Some(text) = value.value.as_ref().and_then(scalar) {
        return text;
    }
    match value.value {
        Some(Field::BytesValue(bytes)) => String::from_utf8_lossy(bytes),
        Some(Field::ArrayValue(_) | Field::KvlistValue(_)) => canonical(&json_value(Some(value)))
            .unwrap_or_default()
            .into(),
        _ => Cow::default(),
    }
}

/// The text of what is one value.
fn scalar<'a>(value: &Field<'a>) -> Option<Cow<'a, str>> {
    Some(match value {
        Field::StringValue(text) => (*text).into(),
        Field::IntValue(number) => number.to_string().into(),
        Field::DoubleValue(number) => float_text(*number).into(),
        Field::BoolValue(flag) => if *flag { "true" } else { "false" }.into(),
        _ => return None,
    })
}

/// A float as the text of an attribute, spelled as in every row stored so far.
pub fn float_text(value: f64) -> String {
    if value.is_nan() {
        return "NaN".into();
    }
    if value.is_infinite() {
        return if value > 0.0 { "+Inf" } else { "-Inf" }.into();
    }
    let scientific = format!("{value:e}");
    let (digits, power) = scientific.split_once('e').unwrap_or((&scientific, "0"));
    match power.parse::<i32>() {
        Ok(-4..6) => value.to_string(),
        Ok(power) => format!("{digits}e{power:+03}"),
        Err(_) => scientific,
    }
}

/// Bytes are base64, and a number JSON does not know is its text.
pub fn json_value(value: Option<&AnyValue>) -> Value {
    match value.and_then(|value| value.value.as_ref()) {
        Some(Field::StringValue(text)) => json!(text),
        Some(Field::IntValue(number)) => json!(number),
        Some(Field::DoubleValue(number)) if number.is_finite() => json!(number),
        Some(Field::DoubleValue(number)) => json!(float_text(*number)),
        Some(Field::BoolValue(flag)) => json!(flag),
        Some(Field::BytesValue(bytes)) => json!(STANDARD.encode(bytes)),
        Some(Field::ArrayValue(list)) => {
            let items = list.values.iter();
            items.map(|item| json_value(Some(item))).collect()
        }
        Some(Field::KvlistValue(list)) => json_object(&list.values),
        _ => Value::Null,
    }
}

pub fn json_object(attributes: &[KeyValue]) -> Value {
    let fields = attributes.iter();
    let fields: BTreeMap<_, _> = fields
        .map(|field| (field.key.to_owned(), json_value(field.value.as_ref())))
        .collect();
    fields.into_iter().collect()
}

/// The attributes with one value, as text.
pub fn attrs<'a>(attributes: &[KeyValue<'a>]) -> Map<'a> {
    let mut entries = Vec::with_capacity(attributes.len());
    push_attrs(&mut entries, attributes);
    map(entries)
}

/// The same, to change them.
pub fn fields(attributes: &[KeyValue]) -> BTreeMap<String, String> {
    attrs(attributes).to_fields()
}

/// Sorts the attributes of many records as [`attrs`] does. A program sends the same few lists of names
/// over and over, so it is remembered how each was sorted.
pub struct Orders<'a> {
    /// What each of the maps has besides, which counts less than the attributes.
    before: Vec<(&'a str, &'a str)>,
    /// The same, but it counts more.
    after: Option<(&'a str, &'a str)>,
    /// Names to look out for.
    wanted: &'static [&'static str],
    /// Whether the last attributes had one of them.
    pub has_wanted: bool,
    known: Vec<Order<'a>>,
    /// Which of them the next new one replaces.
    oldest: usize,
}

struct Order<'a> {
    /// The names as they were sent.
    names: Vec<&'a str>,
    /// What is kept, in the order of the names.
    places: Vec<Place>,
    has_wanted: bool,
    has_session: bool,
    /// By which the store knows the sorted names again.
    id: u64,
}

/// Where a value is.
enum Place {
    Before(usize),
    Attribute(usize),
    After,
}

impl<'a> Orders<'a> {
    const MOST: usize = 8;

    pub fn new(wanted: &'static [&'static str]) -> Self {
        Self {
            before: vec![],
            after: None,
            wanted,
            has_wanted: false,
            known: vec![],
            oldest: 0,
        }
    }

    /// For the points of a source, whose maps are those of [`tags`].
    pub fn of_points(source: &'a Map<'a>, server: &'a str) -> Self {
        Self {
            before: source.iter().collect(),
            after: (!server.is_empty()).then_some((SERVER, server)),
            ..Self::new(&[])
        }
    }

    /// Makes `map` that of `attributes`, unless one of them has no value that is a text. Then it tells
    /// so, and the map is of no use.
    pub fn sort(&mut self, attributes: &[KeyValue<'a>], map: &mut Map<'a>) -> bool {
        let is_same = |order: &Order| {
            order.names.len() == attributes.len()
                && order.names.iter().zip(attributes).all(|(a, b)| *a == b.key)
        };
        let known = self.known.iter().position(is_same);
        let known = known.unwrap_or_else(|| self.remember(attributes));
        let order = &self.known[known];
        self.has_wanted = order.has_wanted;
        let is_whole = map.refill(order.id, |entries| {
            for place in &order.places {
                match *place {
                    Place::Before(place) => {
                        let (name, value) = self.before[place];
                        entries.push((name, value.into()));
                    }
                    Place::Attribute(place) => push(entries, &attributes[place])?,
                    Place::After => {
                        let (name, value) = self.after?;
                        entries.push((name, value.into()));
                    }
                }
            }
            Some(())
        });
        if order.has_session && is_whole.is_some() {
            spell_session(map);
        }
        is_whole.is_some()
    }

    fn remember(&mut self, attributes: &[KeyValue<'a>]) -> usize {
        let names: Vec<_> = attributes.iter().map(|field| field.key).collect();
        let before = self.before.iter().zip(0..);
        let before = before.map(|((name, _), place)| (*name, Place::Before(place)));
        let kept = names.iter().copied().zip(0..);
        let kept = kept.filter(|(name, _)| *name != DEBUG_IDS);
        let kept = kept.map(|(name, place)| (name, Place::Attribute(place)));
        let after = self.after.map(|(name, _)| (name, Place::After));
        let mut places: Vec<_> = before.chain(kept).chain(after).collect();
        sort(&mut places);
        let order = Order {
            has_wanted: names.iter().any(|name| self.wanted.contains(name)),
            has_session: places.iter().any(|(name, _)| *name == SESSION),
            places: places.into_iter().map(|(_, place)| place).collect(),
            names,
            id: new_id(),
        };
        if self.known.len() < Self::MOST {
            self.known.push(order);
            return self.known.len() - 1;
        }
        let place = self.oldest;
        self.oldest = (place + 1) % Self::MOST;
        self.known[place] = order;
        place
    }
}

fn push_attrs<'a>(entries: &mut Vec<(&'a str, Cow<'a, str>)>, attributes: &[KeyValue<'a>]) {
    for field in attributes.iter().filter(|field| field.key != DEBUG_IDS) {
        push(entries, field);
    }
}

/// Adds the attribute if its value is a text. Each kind of value is written where it stays, because a
/// CPU has to wait for one that is written in parts and then moved as a whole.
fn push<'a>(entries: &mut Vec<(&'a str, Cow<'a, str>)>, attribute: &KeyValue<'a>) -> Option<()> {
    let name = attribute.key;
    match attribute.value.as_ref()?.value.as_ref()? {
        Field::StringValue(text) => entries.push((name, Cow::Borrowed(text))),
        Field::IntValue(number) => entries.push((name, Cow::Owned(number.to_string()))),
        value => entries.push((name, scalar(value)?)),
    }
    Some(())
}

/// The attributes of a point: those of its source, its own, and the name of its server.
pub fn tags<'a>(source: &'a Map<'a>, attributes: &[KeyValue<'a>], server: &'a str) -> Map<'a> {
    let mut entries = Vec::with_capacity(source.iter().len() + attributes.len() + 1);
    entries.extend(source.iter().map(|(name, value)| (name, value.into())));
    push_attrs(&mut entries, attributes);
    if !server.is_empty() {
        entries.push((SERVER, server.into()));
    }
    map(entries)
}

/// Whether [`attrs`] and [`stored_attrs`] have the same texts for them, but for a stack trace.
pub fn are_plain(attributes: &[KeyValue]) -> bool {
    attributes.iter().all(|field| {
        let value = field.value.as_ref().and_then(|value| value.value.as_ref());
        matches!(
            value,
            Some(Field::StringValue(_) | Field::IntValue(_) | Field::BoolValue(_))
        )
    })
}

/// All attributes of a span as text. Lists and maps are JSON, bytes base64.
pub fn stored_attrs<'a>(attributes: &[KeyValue<'a>]) -> Map<'a> {
    let mut entries: Vec<(&str, Cow<str>)> = Vec::with_capacity(attributes.len());
    for field in attributes {
        if [DEBUG_IDS, "exception.stacktrace"].contains(&field.key) {
            continue;
        }
        let text = match field.value.as_ref().and_then(|value| value.value.as_ref()) {
            Some(Field::StringValue(text)) => (*text).into(),
            Some(Field::IntValue(number)) => number.to_string().into(),
            Some(Field::BoolValue(flag)) => if *flag { "true" } else { "false" }.into(),
            Some(Field::StringValueStrindex(_)) | None => {
                // Without a value it is not stored, and neither is what it was before.
                entries.retain(|(key, _)| *key != field.key);
                continue;
            }
            Some(_) => match json_value(field.value.as_ref()) {
                Value::String(text) => text.into(),
                value => canonical(&value).unwrap_or_default().into(),
            },
        };
        entries.push((field.key, text));
    }
    map(entries)
}

/// The attributes with their types.
pub fn typed_attrs(attributes: &[KeyValue]) -> Value {
    let mut out = json_object(attributes);
    if let Some(fields) = out.as_object_mut() {
        fields.shift_remove(DEBUG_IDS);
        if let Some(Value::String(session)) = fields.get_mut(SESSION) {
            canonical_id(session);
        }
    }
    out
}

pub fn string_attr<'a>(attributes: &[KeyValue<'a>], key: &str) -> &'a str {
    let mut found = attributes.iter().filter(|attribute| attribute.key == key);
    found
        .find_map(
            |attribute| match attribute.value.as_ref()?.value.as_ref()? {
                Field::StringValue(text) => Some(*text),
                _ => None,
            },
        )
        .unwrap_or_default()
}

/// The time of a record in nanoseconds. Past 2262 no column holds it, and one such row would refuse
/// the whole insert, so it wraps around as it does in a signed number.
pub fn otel_nanos(nanos: u64) -> i64 {
    const FIRST_WHOLE_SECOND: i64 = i64::MIN / 1_000_000_000 * 1_000_000_000;
    nanos.cast_signed().max(FIRST_WHOLE_SECOND)
}

fn otel_time(nanos: u64) -> String {
    stamp(DateTime::from_timestamp_nanos(otel_nanos(nanos)))
}

/// Now, as the time of a record.
pub fn now_nanos() -> i64 {
    Utc::now().timestamp_nanos_opt().unwrap_or(i64::MAX)
}

/// When something happened by a device's clock, in nanoseconds. A clock that is not set, or set past
/// what the stores can hold, is no use: then it has just happened.
pub fn received_at(nanos: u64) -> String {
    if nanos == 0 || nanos > u64::from(u32::MAX) * 1_000_000_000 {
        crate::time::now()
    } else {
        otel_time(nanos)
    }
}

/// An id of `length` bytes. Empty when it is of another length or only zeros.
pub fn otel_id(id: &[u8], length: usize) -> &[u8] {
    if id.len() == length && id.iter().any(|byte| *byte != 0) {
        id
    } else {
        &[]
    }
}

#[cfg(test)]
mod tests {
    use crate::models::otlp::AnyValue;

    use super::*;

    fn attribute<'a>(key: &'a str, value: Option<Field<'a>>) -> KeyValue<'a> {
        KeyValue {
            key,
            value: Some(AnyValue { value }),
            ..KeyValue::default()
        }
    }

    #[test]
    fn a_known_order_changes_nothing() {
        const ID: &str = "0190A7E5-0000-7000-8000-00000000ABCD";
        let text = |key, value| attribute(key, Some(Field::StringValue(value)));
        let mut lists = vec![
            vec![],
            vec![text("b", "1"), text("a", "2")],
            vec![text("a", "1"), text("b", "2"), text("a", "3")],
            vec![text(SESSION, ID), text(DEBUG_IDS, "{}")],
            vec![attribute("n", Some(Field::IntValue(-5))), text("host", "h")],
            vec![text("a", "1"), attribute("none", None)],
            vec![text(SERVER, "own"), text("zone", "z")],
        ];
        let names: Vec<_> = (0..Orders::MOST + 2).map(|n| format!("k{n}")).collect();
        lists.extend(
            names
                .iter()
                .map(|name| vec![text(name, "x"), text("a", "y")]),
        );
        let source = map(vec![("host", "source".into()), ("zone", "s".into())]);
        let entries = |map: &Map| -> Vec<(String, String)> {
            let entries = map.iter();
            entries.map(|(a, b)| (a.into(), b.into())).collect()
        };
        let mut orders = Orders::new(&["n"]);
        let mut of_points = Orders::of_points(&source, "server");
        let mut sorted = Map::default();
        for list in [&lists[..], &lists, &lists].concat() {
            let has_text = list
                .iter()
                .all(|a| a.value.as_ref().unwrap().value.is_some());
            assert_eq!(orders.sort(&list, &mut sorted), has_text);
            assert_eq!(orders.has_wanted, list.iter().any(|a| a.key == "n"));
            if has_text {
                assert_eq!(entries(&sorted), entries(&attrs(&list)));
            }
            assert_eq!(of_points.sort(&list, &mut sorted), has_text);
            if has_text {
                assert_eq!(entries(&sorted), entries(&tags(&source, &list, "server")));
            }
        }
        assert_eq!(orders.known.len(), Orders::MOST);
    }
}
