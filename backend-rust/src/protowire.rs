//! protobuf-go's proto.Unmarshal as far as its outcome shows: which inputs fail and with which
//! error, a known field of the wrong wire type kept as an unknown field. `check` returns the
//! message with only the fields protobuf-go decodes, which prost then reads the same way.

#[derive(Clone, Copy, PartialEq)]
pub enum K {
    Bool,
    Bytes,
    Double,
    Enum,
    Fixed32,
    Fixed64,
    Int32,
    Int64,
    Message,
    Sfixed64,
    Sint32,
    String,
    Uint32,
    Uint64,
}

pub type Field = (
    u64,
    K,
    bool,
    Option<&'static Msg>,
    &'static str,
    &'static str,
    &'static [(&'static str, i32)],
);
pub struct Msg(pub &'static [Field]);

include!("protowire_schema.rs");

pub use OPENTELEMETRY_PROTO_COLLECTOR_LOGS_V1_EXPORTLOGSSERVICEREQUEST as LOGS;
pub use OPENTELEMETRY_PROTO_COLLECTOR_METRICS_V1_EXPORTMETRICSSERVICEREQUEST as METRICS;
pub use OPENTELEMETRY_PROTO_COLLECTOR_PROFILES_V1DEVELOPMENT_EXPORTPROFILESSERVICEREQUEST as PROFILES;
pub use OPENTELEMETRY_PROTO_COLLECTOR_TRACE_V1_EXPORTTRACESERVICEREQUEST as TRACES;

/// The reference binary's errors.New prefix is "proto:" and a no-break space.
pub const DECODE: &str = "proto:\u{a0}cannot parse invalid wire-format data";
const UTF8: &str = "string field contains invalid UTF-8";
const DEPTH: &str = "proto:\u{a0}exceeded maximum recursion depth";

fn varint(b: &[u8]) -> Option<(u64, usize)> {
    let mut v = 0u64;
    for i in 0..10 {
        let &c = b.get(i)?;
        if i == 9 && c >= 2 {
            return None;
        }
        v |= u64::from(c & 0x7f) << (7 * i);
        if c < 0x80 {
            return Some((v, i + 1));
        }
    }
    None
}

pub fn put_varint(out: &mut Vec<u8>, mut v: u64) {
    while v >= 0x80 {
        out.push(v as u8 | 0x80);
        v >>= 7;
    }
    out.push(v as u8);
}

fn bytes(b: &[u8]) -> Option<(&[u8], usize)> {
    let (n, k) = varint(b)?;
    let rest = &b[k..];
    (n <= rest.len() as u64).then(|| (&rest[..n as usize], k + n as usize))
}

/// ConsumeFieldValue for a field kept as unknown.
fn skip(num: u64, wire: u64, b: &[u8], depth: i64) -> Option<usize> {
    match wire {
        0 => varint(b).map(|v| v.1),
        1 => (b.len() >= 8).then_some(8),
        2 => bytes(b).map(|v| v.1),
        5 => (b.len() >= 4).then_some(4),
        3 => {
            if depth < 0 {
                return None;
            }
            let mut at = 0;
            loop {
                let (tag, n) = varint(&b[at..])?;
                if tag >> 3 == 0 || tag >> 3 > i32::MAX as u64 {
                    return None;
                }
                at += n;
                if tag & 7 == 4 {
                    return (tag >> 3 == num).then_some(at);
                }
                at += skip(tag >> 3, tag & 7, &b[at..], depth - 1)?;
            }
        }
        _ => None,
    }
}

fn wire_of(kind: K) -> u64 {
    match kind {
        K::Double | K::Fixed64 | K::Sfixed64 => 1,
        K::Fixed32 => 5,
        K::Bytes | K::String | K::Message => 2,
        _ => 0,
    }
}

fn message(schema: &Msg, mut b: &[u8], depth: i64, out: &mut Vec<u8>) -> Result<(), &'static str> {
    if depth < 0 {
        return Err(DEPTH);
    }
    while !b.is_empty() {
        let (tag, n) = varint(b).ok_or(DECODE)?;
        let (num, wire) = (tag >> 3, tag & 7);
        if num == 0 || num > (1 << 29) - 1 {
            return Err(DECODE);
        }
        if wire == 4 {
            return Err(DECODE);
        }
        b = &b[n..];
        let field = schema.0.iter().find(|f| f.0 == num);
        let used = match field {
            Some(&(_, kind, _, sub, ..)) if wire == wire_of(kind) => {
                let used = match wire {
                    0 => varint(b).ok_or(DECODE)?.1,
                    1 => (b.len() >= 8).then_some(8).ok_or(DECODE)?,
                    5 => (b.len() >= 4).then_some(4).ok_or(DECODE)?,
                    _ => {
                        let (data, used) = bytes(b).ok_or(DECODE)?;
                        if kind == K::String && std::str::from_utf8(data).is_err() {
                            return Err(UTF8);
                        }
                        if let Some(sub) = sub {
                            let mut inner = vec![];
                            message(sub, data, depth - 1, &mut inner)?;
                            put_varint(out, tag);
                            put_varint(out, inner.len() as u64);
                            out.extend(inner);
                            b = &b[used..];
                            continue;
                        }
                        used
                    }
                };
                put_varint(out, tag);
                out.extend_from_slice(&b[..used]);
                used
            }
            Some(&(_, kind, true, ..))
                if wire == 2 && !matches!(kind, K::String | K::Bytes | K::Message) =>
            {
                let (data, used) = bytes(b).ok_or(DECODE)?;
                let width = match wire_of(kind) {
                    1 => 8,
                    5 => 4,
                    _ => 0,
                };
                if width == 0 {
                    let mut rest = data;
                    while !rest.is_empty() {
                        rest = &rest[varint(rest).ok_or(DECODE)?.1..];
                    }
                } else if data.len() % width != 0 {
                    return Err(DECODE);
                }
                put_varint(out, tag);
                out.extend_from_slice(&b[..used]);
                used
            }
            _ => skip(num, wire, b, 10_000).ok_or(DECODE)?,
        };
        b = &b[used..];
    }
    Ok(())
}

/// The fields protobuf-go decodes from `data`, or the error it returns.
pub fn check(schema: &Msg, data: &[u8]) -> Result<Vec<u8>, &'static str> {
    let mut out = Vec::with_capacity(data.len());
    message(schema, data, 9999, &mut out)?;
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn like_protobuf_go() {
        assert_eq!(check(&TRACES, b"\xff\xff"), Err(DECODE));
        assert_eq!(check(&TRACES, b"\x08\x05"), Ok(vec![]));
        assert_eq!(
            check(&TRACES, b"\x0a\x08\x0a\x06\x0a\x04\x0a\x02\xff\xfe"),
            Err(UTF8)
        );
        assert_eq!(check(&TRACES, b"\x0b\x10\x01\x0c"), Ok(vec![]));
        assert_eq!(check(&TRACES, b"\x0c"), Err(DECODE));
        assert_eq!(
            check(&TRACES, b"\x0a\x02\x0a\x00"),
            Ok(b"\x0a\x02\x0a\x00".to_vec())
        );
        assert_eq!(check(&PROFILES, b"\x12\x03\x28\x01\xff"), Err(DECODE));
    }
}
