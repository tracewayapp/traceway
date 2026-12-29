//! What OpenTelemetry sends, read where it is: texts and bytes stay in the request, where prost's own
//! types copy each of them. The two take and refuse the same requests.
//!
//! The names and numbers are those of <https://github.com/open-telemetry/opentelemetry-proto>.

use std::mem;

use prost::encoding::{WireType, decode_varint};

/// Not a message, or not of this kind. What is wrong is for prost to tell.
#[derive(Debug)]
pub struct Invalid;

type Result<T> = std::result::Result<T, Invalid>;

/// How many messages prost lets be in one another.
const MAX_DEPTH: usize = 100;

/// Reads a whole request, and tells whether prost would write just the same bytes.
pub fn read<'a, M: Message<'a>>(data: &'a [u8]) -> Result<(M, bool)> {
    let mut input = Reader {
        rest: data,
        depth: MAX_DEPTH,
        is_again: false,
        is_canonical: true,
    };
    let mut message = M::default();
    input.fields(&mut message)?;
    Ok((message, input.is_canonical))
}

/// How deep the records of a [`LogsOutline`] are in it.
const ITEM_DEPTH: usize = 3;

/// Reads one record of a [`LogsOutline`] in the place of another.
pub fn read_record<'a>(data: &'a [u8], record: &mut LogRecord<'a>) -> Result<()> {
    let mut attributes = mem::take(&mut record.attributes);
    attributes.clear();
    *record = LogRecord {
        attributes,
        ..LogRecord::default()
    };
    read_item(data, record)
}

fn read_item<'a>(data: &'a [u8], item: &mut impl Message<'a>) -> Result<()> {
    let mut input = Reader {
        rest: data,
        depth: MAX_DEPTH - ITEM_DEPTH,
        is_again: false,
        is_canonical: true,
    };
    input.fields(item)
}

/// What of a `ResourceSpans` or a `ScopeSpans` is before and after the items in it, which is the same for
/// each of them. For bytes as prost writes them.
pub fn around_items(message: &[u8]) -> Result<[&[u8]; 2]> {
    const ITEMS: u32 = 2;
    let mut input = Reader {
        rest: message,
        depth: MAX_DEPTH,
        is_again: false,
        is_canonical: true,
    };
    let mut around = [message, &[]];
    while !input.rest.is_empty() {
        let before = message.len() - input.rest.len();
        let (number, wire) = input.key()?;
        input.skip(number, wire)?;
        if number == ITEMS {
            around = [&around[0][..before.min(around[0].len())], input.rest];
        }
    }
    Ok(around)
}

pub trait Message<'a>: Default {
    fn field(&mut self, number: u32, wire: WireType, input: &mut Reader<'a>) -> Result<()>;

    /// The bytes it was read from.
    fn keep(&mut self, _: &'a [u8]) {}
}

pub struct Reader<'a> {
    /// Of the message under way.
    rest: &'a [u8],
    /// How many messages may still begin within it.
    depth: usize,
    /// Whether the field before this one had the same number.
    is_again: bool,
    is_canonical: bool,
}

impl<'a> Reader<'a> {
    fn varint(&mut self) -> Result<u64> {
        if let [byte @ 0..0x80, rest @ ..] = self.rest {
            self.rest = rest;
            return Ok(u64::from(*byte));
        }
        let before = self.rest;
        let value = decode_varint(&mut self.rest).map_err(|_| Invalid)?;
        // The last of several bytes has the highest digits, which can be left out if they are zeros.
        self.is_canonical &= before[before.len() - self.rest.len() - 1] != 0;
        Ok(value)
    }

    fn take(&mut self, length: usize) -> Result<&'a [u8]> {
        let (taken, rest) = self.rest.split_at_checked(length).ok_or(Invalid)?;
        self.rest = rest;
        Ok(taken)
    }

    fn array<const N: usize>(&mut self) -> Result<[u8; N]> {
        let (taken, rest) = self.rest.split_first_chunk().ok_or(Invalid)?;
        self.rest = rest;
        Ok(*taken)
    }

    fn delimited(&mut self) -> Result<&'a [u8]> {
        let length = usize::try_from(self.varint()?).map_err(|_| Invalid)?;
        self.take(length)
    }

    fn key(&mut self) -> Result<(u32, WireType)> {
        let key = u32::try_from(self.varint()?).map_err(|_| Invalid)?;
        let wire = WireType::try_from(u64::from(key & 7)).map_err(|_| Invalid)?;
        match key >> 3 {
            0 => Err(Invalid),
            number => Ok((number, wire)),
        }
    }

    fn fields(&mut self, message: &mut impl Message<'a>) -> Result<()> {
        let mut last = 0;
        while !self.rest.is_empty() {
            let (number, wire) = self.key()?;
            self.is_canonical &= number >= last;
            self.is_again = number == last;
            last = number;
            message.field(number, wire, self)?;
        }
        Ok(())
    }

    fn message(&mut self, wire: WireType, message: &mut impl Message<'a>) -> Result<()> {
        expect(wire, WireType::LengthDelimited)?;
        self.depth = self.depth.checked_sub(1).ok_or(Invalid)?;
        let inside = self.delimited()?;
        let after = mem::replace(&mut self.rest, inside);
        self.fields(message)?;
        message.keep(inside);
        self.rest = after;
        self.depth += 1;
        Ok(())
    }

    /// A field that a newer OpenTelemetry has.
    fn skip(&mut self, number: u32, wire: WireType) -> Result<()> {
        self.is_canonical = false;
        let depth = self.depth.checked_sub(1).ok_or(Invalid)?;
        match wire {
            WireType::Varint => drop(self.varint()?),
            WireType::SixtyFourBit => drop(self.take(8)?),
            WireType::ThirtyTwoBit => drop(self.take(4)?),
            WireType::LengthDelimited => drop(self.delimited()?),
            WireType::StartGroup => loop {
                match self.key()? {
                    (end, WireType::EndGroup) if end == number => break,
                    (_, WireType::EndGroup) => return Err(Invalid),
                    (inner, wire) => {
                        self.depth = depth;
                        self.skip(inner, wire)?;
                        self.depth = depth + 1;
                    }
                }
            },
            WireType::EndGroup => return Err(Invalid),
        }
        Ok(())
    }

    /// Adds an attribute whose name is short, and whose value is a short text or a small number, as they
    /// nearly all are. Any other is left for [`Self::message`], which says the same of these.
    fn usual_attribute(&mut self, to: &mut Vec<KeyValue<'a>>) -> Option<()> {
        /// What comes behind the first byte, when that is the length of all of it.
        fn within(bytes: &[u8]) -> Option<&[u8]> {
            let (length, inside) = bytes.split_first()?;
            (*length < 0x80 && usize::from(*length) == inside.len()).then_some(inside)
        }

        /// Is written out for each kind, whose parts then go where they stay. Otherwise they would go
        /// through the stack, written one by one and read together right away: a CPU has to wait there.
        #[inline(always)]
        fn add<'a>(to: &mut Vec<KeyValue<'a>>, key: &'a str, value: Value<'a>) {
            let value = Some(AnyValue { value: Some(value) });
            to.push(KeyValue {
                key,
                value,
                key_strindex: 0,
            });
        }

        let [length @ 0..0x80, rest @ ..] = self.rest else {
            return None;
        };
        let (attribute, rest) = rest.split_at_checked(usize::from(*length))?;
        let [0x0a, length @ 1..0x80, named @ ..] = attribute else {
            return None;
        };
        let (key, value) = named.split_at_checked(usize::from(*length))?;
        let value = within(value.strip_prefix(&[0x12])?)?;
        let key = str::from_utf8(key).ok()?;
        // It and its value are messages in this one.
        self.depth.checked_sub(2)?;
        match value {
            [0x0a, text @ ..] => {
                let text = str::from_utf8(within(text)?).ok()?;
                add(to, key, Value::StringValue(text));
            }
            [0x18, number @ 0..0x80] => add(to, key, Value::IntValue((*number).into())),
            [0x18, low @ 0x80..=0xff, high @ 1..0x80] => {
                let number = i64::from(low & 0x7f) | i64::from(*high) << 7;
                add(to, key, Value::IntValue(number));
            }
            _ => return None,
        }
        self.rest = rest;
        Some(())
    }

    /// Notes a field that has one value, which prost leaves out when it is the default.
    fn once(&mut self, is_default: bool) {
        self.is_canonical &= !is_default && !self.is_again;
    }
}

fn expect(wire: WireType, expected: WireType) -> Result<()> {
    if wire == expected {
        Ok(())
    } else {
        Err(Invalid)
    }
}

/// The kinds of fields there are in protobuf.
mod kinds {
    use super::*;

    type Input<'i, 'a> = &'i mut Reader<'a>;

    pub fn message<'a, M: Message<'a>>(
        to: &mut Option<M>,
        wire: WireType,
        input: Input<'_, 'a>,
    ) -> Result<()> {
        input.is_canonical &= !input.is_again;
        input.message(wire, to.get_or_insert_default())
    }

    pub fn messages<'a, M: Message<'a>>(
        to: &mut Vec<M>,
        wire: WireType,
        input: Input<'_, 'a>,
    ) -> Result<()> {
        make_room(to, input);
        to.push(M::default());
        input.message(wire, to.last_mut().ok_or(Invalid)?)
    }

    pub fn attributes<'a>(
        to: &mut Vec<KeyValue<'a>>,
        wire: WireType,
        input: Input<'_, 'a>,
    ) -> Result<()> {
        make_room(to, input);
        match wire {
            WireType::LengthDelimited if input.usual_attribute(to).is_some() => Ok(()),
            _ => messages(to, wire, input),
        }
    }

    /// Messages to be read later, one at a time.
    pub fn unread<'a>(to: &mut Vec<&'a [u8]>, wire: WireType, input: Input<'_, 'a>) -> Result<()> {
        expect(wire, WireType::LengthDelimited)?;
        make_room(to, input);
        to.push(input.delimited()?);
        Ok(())
    }

    /// Before the first of a list of messages.
    fn make_room<T>(to: &mut Vec<T>, input: &Reader) {
        if to.is_empty() {
            // The others are mostly about as long as the first, and each has at least two bytes.
            const MOST: usize = 4096;
            let mut ahead = input.rest;
            let first = decode_varint(&mut ahead).unwrap_or_default() as usize;
            let others = ahead.len() / first.saturating_add(2);
            to.reserve(1 + others.min(MOST));
        }
    }

    pub fn bytes<'a>(to: &mut &'a [u8], wire: WireType, input: Input<'_, 'a>) -> Result<()> {
        expect(wire, WireType::LengthDelimited)?;
        *to = input.delimited()?;
        input.once(to.is_empty());
        Ok(())
    }

    pub fn string<'a>(to: &mut &'a str, wire: WireType, input: Input<'_, 'a>) -> Result<()> {
        let mut text = &[][..];
        bytes(&mut text, wire, input)?;
        *to = str::from_utf8(text).map_err(|_| Invalid)?;
        Ok(())
    }

    pub fn strings<'a>(to: &mut Vec<&'a str>, wire: WireType, input: Input<'_, 'a>) -> Result<()> {
        expect(wire, WireType::LengthDelimited)?;
        to.push(str::from_utf8(input.delimited()?).map_err(|_| Invalid)?);
        Ok(())
    }

    macro_rules! numbers {
        ($($kind:ident: $type:ty, $wire:ident, $read:expr;)*) => {$(
            pub fn $kind(to: &mut $type, wire: WireType, input: Input) -> Result<()> {
                expect(wire, WireType::$wire)?;
                *to = $read(input)?;
                input.once(*to == <$type>::default());
                Ok(())
            }
        )*};
    }
    numbers! {
        boolean: bool, Varint, |input: Input| input.varint().map(|number| {
            input.is_canonical &= number == 1;
            number != 0
        });
        int32: i32, Varint, |input: Input| input.varint().map(|number| {
            let kept = number as i32;
            input.is_canonical &= i64::from(kept).cast_unsigned() == number;
            kept
        });
        uint32: u32, Varint, |input: Input| input.varint().map(|number| {
            let kept = number as u32;
            input.is_canonical &= u64::from(kept) == number;
            kept
        });
        sint32: i32, Varint, |input: Input| input.varint().map(|number| {
            let kept = number as u32;
            (kept >> 1).cast_signed() ^ -(kept & 1).cast_signed()
        });
        int64: i64, Varint, |input: Input| input.varint().map(u64::cast_signed);
        fixed32: u32, ThirtyTwoBit, |input: Input| input.array().map(u32::from_le_bytes);
        fixed64: u64, SixtyFourBit, |input: Input| input.array().map(u64::from_le_bytes);
        sfixed64: i64, SixtyFourBit, |input: Input| input.array().map(i64::from_le_bytes);
        double: f64, SixtyFourBit, |input: Input| input.array().map(f64::from_le_bytes);
    }

    pub fn optional_double(to: &mut Option<f64>, wire: WireType, input: Input) -> Result<()> {
        double(to.get_or_insert_default(), wire, input)
    }

    /// Numbers one by one, or all of them in one field.
    fn repeated<T>(
        to: &mut Vec<T>,
        wire: WireType,
        single: WireType,
        input: Input,
        read: impl Fn(&mut Reader) -> Result<T>,
    ) -> Result<()> {
        if wire != WireType::LengthDelimited {
            expect(wire, single)?;
            to.push(read(input)?);
            return Ok(());
        }
        let inside = input.delimited()?;
        let after = mem::replace(&mut input.rest, inside);
        while !input.rest.is_empty() {
            to.push(read(input)?);
        }
        input.rest = after;
        Ok(())
    }

    pub fn many_fixed64(to: &mut Vec<u64>, wire: WireType, input: Input) -> Result<()> {
        repeated(to, wire, WireType::SixtyFourBit, input, |input| {
            input.array().map(u64::from_le_bytes)
        })
    }

    pub fn many_double(to: &mut Vec<f64>, wire: WireType, input: Input) -> Result<()> {
        repeated(to, wire, WireType::SixtyFourBit, input, |input| {
            input.array().map(f64::from_le_bytes)
        })
    }

    pub fn many_uint64(to: &mut Vec<u64>, wire: WireType, input: Input) -> Result<()> {
        repeated(to, wire, WireType::Varint, input, |input| input.varint())
    }
}

macro_rules! messages {
    ($($(#[$about:meta])* $name:ident $(<$life:lifetime>)? $({$raw:ident})? {
        $($number:literal $kind:ident $field:ident: $type:ty,)*
    })*) => {$(
        $(#[$about])*
        #[derive(Clone, Debug, Default, PartialEq)]
        #[allow(dead_code)]
        pub struct $name $(<$life>)? {
            $(pub $field: $type,)*
            $(
                /// All of it, as it was sent.
                pub $raw: &'a [u8],
            )?
        }

        impl<'a> Message<'a> for $name $(<$life>)? {
            fn field(&mut self, number: u32, wire: WireType, input: &mut Reader<'a>) -> Result<()> {
                match number {
                    $($number => kinds::$kind(&mut self.$field, wire, input),)*
                    _ => input.skip(number, wire),
                }
            }

            $(fn keep(&mut self, raw: &'a [u8]) {
                self.$raw = raw;
            })?
        }
    )*};
}

/// The fields of a message of which only the last one that was sent counts.
macro_rules! one_of {
    ($message:ident { $($field:ident: $type:ty,)* } $of:ident: $enum:ident $(<$life:lifetime>)? {
        $($number:literal $kind:ident $variant:ident($value:ty),)*
        $(message $inner:literal $holder:ident($held:ty),)*
    } $($other:literal $other_kind:ident $other_field:ident,)*) => {
        #[derive(Clone, Debug, PartialEq)]
        // They are called what OpenTelemetry calls them.
        #[allow(dead_code, clippy::enum_variant_names)]
        pub enum $enum $(<$life>)? {
            $($variant($value),)*
            $($holder($held),)*
        }

        #[derive(Clone, Debug, Default, PartialEq)]
        #[allow(dead_code)]
        pub struct $message<'a> {
            $(pub $field: $type,)*
            pub $of: Option<$enum $(<$life>)?>,
        }

        impl<'a> Message<'a> for $message<'a> {
            fn field(&mut self, number: u32, wire: WireType, input: &mut Reader<'a>) -> Result<()> {
                match number {
                    $($number => {
                        let mut value = <$value>::default();
                        let is_first = self.$of.is_none();
                        let is_canonical = input.is_canonical;
                        kinds::$kind(&mut value, wire, input)?;
                        // Unlike elsewhere, a default is sent too.
                        input.is_canonical = is_canonical && is_first;
                        self.$of = Some($enum::$variant(value));
                        Ok(())
                    })*
                    $($inner => {
                        input.is_canonical &= self.$of.is_none();
                        if !matches!(self.$of, Some($enum::$holder(_))) {
                            self.$of = Some($enum::$holder(Default::default()));
                        }
                        match &mut self.$of {
                            Some($enum::$holder(held)) => input.message(wire, held),
                            _ => Err(Invalid),
                        }
                    })*
                    $($other => kinds::$other_kind(&mut self.$other_field, wire, input),)*
                    _ => input.skip(number, wire),
                }
            }
        }
    };
}

one_of!(AnyValue {} value: Value<'a> {
    1 string StringValue(&'a str),
    2 boolean BoolValue(bool),
    3 int64 IntValue(i64),
    4 double DoubleValue(f64),
    7 bytes BytesValue(&'a [u8]),
    8 int32 StringValueStrindex(i32),
    message 5 ArrayValue(ArrayValue<'a>),
    message 6 KvlistValue(KeyValueList<'a>),
});

messages! {
    ArrayValue<'a> {
        1 messages values: Vec<AnyValue<'a>>,
    }
    KeyValueList<'a> {
        1 attributes values: Vec<KeyValue<'a>>,
    }
    KeyValue<'a> {
        1 string key: &'a str,
        2 message value: Option<AnyValue<'a>>,
        3 int32 key_strindex: i32,
    }
    InstrumentationScope<'a> {
        1 string name: &'a str,
        2 string version: &'a str,
        3 attributes attributes: Vec<KeyValue<'a>>,
        4 uint32 dropped_attributes_count: u32,
    }
    EntityRef<'a> {
        1 string schema_url: &'a str,
        2 string kind: &'a str,
        3 strings id_keys: Vec<&'a str>,
        4 strings description_keys: Vec<&'a str>,
    }
    Resource<'a> {
        1 attributes attributes: Vec<KeyValue<'a>>,
        2 uint32 dropped_attributes_count: u32,
        3 messages entity_refs: Vec<EntityRef<'a>>,
    }

    LogsRequest<'a> {
        1 messages resource_logs: Vec<ResourceLogs<'a>>,
    }
    ResourceLogs<'a> {
        1 message resource: Option<Resource<'a>>,
        2 messages scope_logs: Vec<ScopeLogs<'a>>,
        3 string schema_url: &'a str,
    }
    ScopeLogs<'a> {
        1 message scope: Option<InstrumentationScope<'a>>,
        2 messages log_records: Vec<LogRecord<'a>>,
        3 string schema_url: &'a str,
    }
    LogRecord<'a> {
        1 fixed64 time_unix_nano: u64,
        2 int32 severity_number: i32,
        3 string severity_text: &'a str,
        5 message body: Option<AnyValue<'a>>,
        6 attributes attributes: Vec<KeyValue<'a>>,
        7 uint32 dropped_attributes_count: u32,
        8 fixed32 flags: u32,
        9 bytes trace_id: &'a [u8],
        10 bytes span_id: &'a [u8],
        11 fixed64 observed_time_unix_nano: u64,
        12 string event_name: &'a str,
    }

    /// A [`LogsRequest`] whose records are still to be read, with [`read_record`].
    LogsOutline<'a> {
        1 messages resource_logs: Vec<ResourceLogsOutline<'a>>,
    }
    ResourceLogsOutline<'a> {
        1 message resource: Option<Resource<'a>>,
        2 messages scope_logs: Vec<ScopeLogsOutline<'a>>,
        3 string schema_url: &'a str,
    }
    ScopeLogsOutline<'a> {
        1 message scope: Option<InstrumentationScope<'a>>,
        2 unread log_records: Vec<&'a [u8]>,
        3 string schema_url: &'a str,
    }

    TracesRequest<'a> {
        1 messages resource_spans: Vec<ResourceSpans<'a>>,
    }
    ResourceSpans<'a> {raw} {
        1 message resource: Option<Resource<'a>>,
        2 messages scope_spans: Vec<ScopeSpans<'a>>,
        3 string schema_url: &'a str,
    }
    ScopeSpans<'a> {raw} {
        1 message scope: Option<InstrumentationScope<'a>>,
        2 messages spans: Vec<Span<'a>>,
        3 string schema_url: &'a str,
    }
    Span<'a> {raw} {
        1 bytes trace_id: &'a [u8],
        2 bytes span_id: &'a [u8],
        3 string trace_state: &'a str,
        4 bytes parent_span_id: &'a [u8],
        5 string name: &'a str,
        6 int32 kind: i32,
        7 fixed64 start_time_unix_nano: u64,
        8 fixed64 end_time_unix_nano: u64,
        9 attributes attributes: Vec<KeyValue<'a>>,
        10 uint32 dropped_attributes_count: u32,
        11 messages events: Vec<Event<'a>>,
        12 uint32 dropped_events_count: u32,
        13 messages links: Vec<Link<'a>>,
        14 uint32 dropped_links_count: u32,
        15 message status: Option<Status<'a>>,
        16 fixed32 flags: u32,
    }
    Event<'a> {
        1 fixed64 time_unix_nano: u64,
        2 string name: &'a str,
        3 attributes attributes: Vec<KeyValue<'a>>,
        4 uint32 dropped_attributes_count: u32,
    }
    Link<'a> {
        1 bytes trace_id: &'a [u8],
        2 bytes span_id: &'a [u8],
        3 string trace_state: &'a str,
        4 attributes attributes: Vec<KeyValue<'a>>,
        5 uint32 dropped_attributes_count: u32,
        6 fixed32 flags: u32,
    }
    Status<'a> {
        2 string message: &'a str,
        3 int32 code: i32,
    }

    MetricsRequest<'a> {
        1 messages resource_metrics: Vec<ResourceMetrics<'a>>,
    }
    ResourceMetrics<'a> {
        1 message resource: Option<Resource<'a>>,
        2 messages scope_metrics: Vec<ScopeMetrics<'a>>,
        3 string schema_url: &'a str,
    }
    ScopeMetrics<'a> {
        1 message scope: Option<InstrumentationScope<'a>>,
        2 messages metrics: Vec<Metric<'a>>,
        3 string schema_url: &'a str,
    }
    Gauge<'a> {
        1 messages data_points: Vec<NumberDataPoint<'a>>,
    }
    Sum<'a> {
        1 messages data_points: Vec<NumberDataPoint<'a>>,
        2 int32 aggregation_temporality: i32,
        3 boolean is_monotonic: bool,
    }
    Histogram<'a> {
        1 messages data_points: Vec<HistogramDataPoint<'a>>,
        2 int32 aggregation_temporality: i32,
    }
    ExponentialHistogram<'a> {
        1 messages data_points: Vec<ExponentialHistogramDataPoint<'a>>,
        2 int32 aggregation_temporality: i32,
    }
    Summary<'a> {
        1 messages data_points: Vec<SummaryDataPoint<'a>>,
    }
    HistogramDataPoint<'a> {
        2 fixed64 start_time_unix_nano: u64,
        3 fixed64 time_unix_nano: u64,
        4 fixed64 count: u64,
        5 optional_double sum: Option<f64>,
        6 many_fixed64 bucket_counts: Vec<u64>,
        7 many_double explicit_bounds: Vec<f64>,
        8 messages exemplars: Vec<Exemplar<'a>>,
        9 attributes attributes: Vec<KeyValue<'a>>,
        10 uint32 flags: u32,
        11 optional_double min: Option<f64>,
        12 optional_double max: Option<f64>,
    }
    ExponentialHistogramDataPoint<'a> {
        1 attributes attributes: Vec<KeyValue<'a>>,
        2 fixed64 start_time_unix_nano: u64,
        3 fixed64 time_unix_nano: u64,
        4 fixed64 count: u64,
        5 optional_double sum: Option<f64>,
        6 sint32 scale: i32,
        7 fixed64 zero_count: u64,
        8 message positive: Option<Buckets>,
        9 message negative: Option<Buckets>,
        10 uint32 flags: u32,
        11 messages exemplars: Vec<Exemplar<'a>>,
        12 optional_double min: Option<f64>,
        13 optional_double max: Option<f64>,
        14 double zero_threshold: f64,
    }
    Buckets {
        1 sint32 offset: i32,
        2 many_uint64 bucket_counts: Vec<u64>,
    }
    SummaryDataPoint<'a> {
        2 fixed64 start_time_unix_nano: u64,
        3 fixed64 time_unix_nano: u64,
        4 fixed64 count: u64,
        5 double sum: f64,
        6 messages quantile_values: Vec<ValueAtQuantile>,
        7 attributes attributes: Vec<KeyValue<'a>>,
        8 uint32 flags: u32,
    }
    ValueAtQuantile {
        1 double quantile: f64,
        2 double value: f64,
    }
}

one_of!(Metric {
    name: &'a str,
    description: &'a str,
    unit: &'a str,
    metadata: Vec<KeyValue<'a>>,
} data: Data<'a> {
    message 5 Gauge(Gauge<'a>),
    message 7 Sum(Sum<'a>),
    message 9 Histogram(Histogram<'a>),
    message 10 ExponentialHistogram(ExponentialHistogram<'a>),
    message 11 Summary(Summary<'a>),
} 1 string name, 2 string description, 3 string unit, 12 messages metadata,);

one_of!(NumberDataPoint {
    attributes: Vec<KeyValue<'a>>,
    start_time_unix_nano: u64,
    time_unix_nano: u64,
    exemplars: Vec<Exemplar<'a>>,
    flags: u32,
} value: Number {
    4 double AsDouble(f64),
    6 sfixed64 AsInt(i64),
} 7 messages attributes,
  2 fixed64 start_time_unix_nano,
  3 fixed64 time_unix_nano,
  5 messages exemplars,
  8 uint32 flags,);

one_of!(Exemplar {
    filtered_attributes: Vec<KeyValue<'a>>,
    time_unix_nano: u64,
    span_id: &'a [u8],
    trace_id: &'a [u8],
} value: Observed {
    3 double AsDouble(f64),
    6 sfixed64 AsInt(i64),
} 7 messages filtered_attributes,
  2 fixed64 time_unix_nano,
  4 bytes span_id,
  5 bytes trace_id,);

#[cfg(test)]
mod tests {
    use opentelemetry_proto::tonic::common::v1::{self as sent, any_value::Value as Sent};
    use prost::Message as _;

    use super::*;

    #[test]
    fn usual_attributes_are_read_like_any() {
        fn reader(rest: &[u8]) -> Reader<'_> {
            Reader {
                rest,
                depth: 2,
                is_again: false,
                is_canonical: true,
            }
        }
        let texts = [0, 1, 127, 128, 300].map(|length| "x".repeat(length));
        let texts = texts.map(Sent::StringValue);
        let numbers = [0, 1, 127, 128, 16_383, 16_384, -1, i64::MAX].map(Sent::IntValue);
        let others = [Sent::BoolValue(true), Sent::DoubleValue(0.5)];
        let mut usual = 0;
        for value in [&texts[..], &numbers, &others].concat() {
            for key in ["", "a", "\u{e9}", &"k".repeat(127), &"k".repeat(128)] {
                let attribute = sent::KeyValue {
                    key: key.into(),
                    value: Some(sent::AnyValue {
                        value: Some(value.clone()),
                    }),
                    ..Default::default()
                };
                let mut data = attribute.encode_length_delimited_to_vec();
                data.push(7);
                let mut read = KeyValue::default();
                let mut any = reader(&data);
                any.message(WireType::LengthDelimited, &mut read).unwrap();
                assert!(any.rest == [7] && any.is_canonical);
                let mut quick = reader(&data);
                let mut added = vec![];
                if quick.usual_attribute(&mut added).is_some() {
                    assert_eq!((added, quick.rest), (vec![read], any.rest));
                    usual += 1;
                } else {
                    assert_eq!((added, quick.rest), (vec![], &*data));
                }
                let mut cut = reader(&data[..data.len() - 2]);
                let mut too_deep = reader(&data);
                too_deep.depth = 1;
                for refused in [&mut cut, &mut too_deep] {
                    let mut added = vec![];
                    assert!(refused.usual_attribute(&mut added).is_none() && added.is_empty());
                }
            }
        }
        assert_eq!(usual, 2 * (2 + 5));
    }
}
