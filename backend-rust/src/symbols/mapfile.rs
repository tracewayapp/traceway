//! Source maps: Go's parser and the `.tw` index it compiles from a map and its bundle.

use super::{
    flat::{Interner, Table, search, u32_at},
    scopes,
};
use serde::{
    Deserialize, Deserializer,
    de::{Error, IgnoredAny, MapAccess, Visitor},
};
use serde_json::value::RawValue;
use std::{borrow::Cow, collections::HashMap, fmt};

const NONE: u32 = u32::MAX;
const MAGIC: [u8; 8] = *b"TWSM\x01\0\0\0";
const HEADER: usize = 24;
const TOKEN: usize = 24;

#[derive(Clone, Copy)]
struct Token {
    line: u32,
    col: u32,
    source: u32,
    source_line: u32,
    source_col: u32,
    name: u32,
}
#[derive(Default)]
struct Map<'a> {
    sources: Vec<Cow<'a, str>>,
    names: Vec<Cow<'a, str>>,
    tokens: Vec<Token>,
}

struct Text<'a>(Cow<'a, str>);
impl<'de: 'a, 'a> Deserialize<'de> for Text<'a> {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        struct V;
        impl<'de> Visitor<'de> for V {
            type Value = Cow<'de, str>;
            fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
                f.write_str("a string")
            }
            fn visit_borrowed_str<E>(self, s: &'de str) -> Result<Self::Value, E> {
                Ok(s.into())
            }
            fn visit_str<E>(self, s: &str) -> Result<Self::Value, E> {
                Ok(s.to_owned().into())
            }
        }
        d.deserialize_str(V).map(Text)
    }
}
#[derive(Default)]
struct Raw<'a> {
    root: Option<Text<'a>>,
    sources: Vec<Option<Text<'a>>>,
    names: Vec<&'a RawValue>,
    mappings: Option<Text<'a>>,
    sections: Option<Vec<Section<'a>>>,
}
// Go matches a key ignoring case, keeps the last of two and leaves a field alone on null.
impl<'de: 'a, 'a> Deserialize<'de> for Raw<'a> {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        struct V;
        impl<'de> Visitor<'de> for V {
            type Value = Raw<'de>;
            fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
                f.write_str("a source map")
            }
            fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Raw<'de>, A::Error> {
                let mut raw = Raw::default();
                while let Some(key) = map.next_key::<Text>()? {
                    match key.0.to_ascii_lowercase().as_str() {
                        "version" => {
                            map.next_value::<Option<i64>>()?;
                        }
                        "sourceroot" => raw.root = map.next_value()?,
                        "sources" => {
                            raw.sources = map.next_value::<Option<_>>()?.unwrap_or_default()
                        }
                        "names" => raw.names = map.next_value::<Option<_>>()?.unwrap_or_default(),
                        "mappings" => raw.mappings = map.next_value()?,
                        "sections" => raw.sections = map.next_value()?,
                        _ => {
                            map.next_value::<IgnoredAny>()?;
                        }
                    }
                }
                Ok(raw)
            }
        }
        d.deserialize_map(V)
    }
}
#[derive(Deserialize)]
struct Section<'a> {
    #[serde(default)]
    offset: Option<Offset>,
    #[serde(default, borrow)]
    map: Option<&'a RawValue>,
}
#[derive(Deserialize, Default)]
struct Offset {
    #[serde(default)]
    line: Option<u32>,
    #[serde(default)]
    column: Option<u32>,
}

fn parse(data: &[u8]) -> serde_json::Result<Map<'_>> {
    let mut de = crate::go_json::reader(data)?;
    let raw = Option::<Raw>::deserialize(&mut de)?.unwrap_or_default();
    de.end()?;
    let mut map = Map::default();
    if let Some(sections) = raw.sections {
        for section in sections {
            let inner = section
                .map
                .ok_or_else(|| Error::custom("section without an embedded map"))?;
            let inner = parse(inner.get().as_bytes())?;
            let offset = section.offset.unwrap_or_default();
            let (line, col) = (offset.line.unwrap_or(0), offset.column.unwrap_or(0));
            let (sources, names) = (map.sources.len() as u32, map.names.len() as u32);
            map.sources.extend(inner.sources);
            map.names.extend(inner.names);
            map.tokens.extend(inner.tokens.into_iter().map(|mut t| {
                if t.line == 0 {
                    t.col = t.col.wrapping_add(col)
                }
                t.line = t.line.wrapping_add(line);
                if t.source != NONE {
                    t.source += sources
                }
                if t.name != NONE {
                    t.name += names
                }
                t
            }));
        }
    } else {
        let root = raw.root.map(|r| r.0).unwrap_or_default();
        map.sources = raw
            .sources
            .into_iter()
            .map(|s| match s {
                Some(s) if root.is_empty() || s.0.contains("://") || s.0.starts_with('/') => s.0,
                Some(s) => format!("{}/{}", root.strip_suffix('/').unwrap_or(&root), s.0).into(),
                None => "".into(),
            })
            .collect();
        map.names = raw
            .names
            .into_iter()
            .map(
                |name| match serde_json::from_str::<Option<Text>>(name.get()) {
                    Ok(name) => name.map(|n| n.0).unwrap_or_default(),
                    Err(_) => name.get().trim_matches('"').into(),
                },
            )
            .collect();
        let mappings = raw.mappings.map(|m| m.0).unwrap_or_default();
        map.tokens = tokens(&mappings, map.sources.len(), map.names.len())
            .ok_or_else(|| Error::custom("invalid mappings"))?;
    }
    map.tokens.sort_by_key(|t| (t.line, t.col));
    Ok(map)
}

fn digit(c: u8) -> Option<u64> {
    Some(u64::from(match c {
        b'A'..=b'Z' => c - b'A',
        b'a'..=b'z' => c - b'a' + 26,
        b'0'..=b'9' => c - b'0' + 52,
        b'+' => 62,
        b'/' => 63,
        _ => return None,
    }))
}
fn tokens(mappings: &str, sources: usize, names: usize) -> Option<Vec<Token>> {
    let mut out = Vec::new();
    let (mut source, mut source_line, mut source_col, mut name) = (0i64, 0i64, 0i64, 0i64);
    for (line, text) in mappings.split(';').enumerate() {
        let mut col = 0i64;
        for segment in text.split(',').filter(|s| !s.is_empty()) {
            let (mut deltas, mut fields) = ([0i64; 5], 0);
            let (mut value, mut shift) = (0u64, 0);
            for c in segment.bytes() {
                let digit = digit(c)?;
                if shift > 58 {
                    return None;
                }
                value |= (digit & 31) << shift;
                if digit & 32 != 0 {
                    shift += 5;
                    continue;
                }
                if let Some(delta) = deltas.get_mut(fields) {
                    let n = (value >> 1) as i64;
                    *delta = if value & 1 != 0 { -n } else { n }
                }
                fields += 1;
                (value, shift) = (0, 0);
            }
            if shift != 0 {
                return None;
            }
            col = col.wrapping_add(deltas[0]);
            let mut token = Token {
                line: line as u32,
                col: col as u32,
                source: NONE,
                source_line: NONE,
                source_col: NONE,
                name: NONE,
            };
            let known = |i: i64, count| usize::try_from(i).is_ok_and(|i| i < count);
            if fields >= 4 {
                source = source.wrapping_add(deltas[1]);
                source_line = source_line.wrapping_add(deltas[2]);
                source_col = source_col.wrapping_add(deltas[3]);
                token.source_line = source_line as u32;
                token.source_col = source_col as u32;
                if known(source, sources) {
                    token.source = source as u32
                }
            }
            if fields >= 5 {
                name = name.wrapping_add(deltas[4]);
                if known(name, names) {
                    token.name = name as u32
                }
            }
            out.push(token);
        }
    }
    Some(out)
}

impl Map<'_> {
    /// The name at a position: that of the first token of the last position at or before it.
    fn name_at(&self, line: u32, col: u32) -> Option<&str> {
        let after = self
            .tokens
            .partition_point(|t| (t.line, t.col) <= (line, col));
        let last = self.tokens.get(after.checked_sub(1)?)?;
        let first =
            self.tokens[..after].partition_point(|t| (t.line, t.col) < (last.line, last.col));
        self.names
            .get(self.tokens[first].name as usize)
            .map(|name| &**name)
    }
}

/// The index of a map: a frame's file, line, column and function for each generated position. A
/// function is named by what the map calls the place where the bundle names it.
pub fn build(map: &[u8], bundle: &[u8]) -> Result<Vec<u8>, String> {
    let map = parse(map).map_err(|e| format!("sourcemap: {e}"))?;
    let scopes = std::str::from_utf8(bundle)
        .map(scopes::transitions)
        .unwrap_or_default();
    let (mut files, mut functions) = (Interner::default(), Interner::default());
    let mut interned: HashMap<u32, i32> = HashMap::new();
    let mut out = Vec::with_capacity(HEADER + map.tokens.len() * TOKEN);
    out.extend(MAGIC);
    out.resize(HEADER, 0);
    let mut scopes = scopes.iter().peekable();
    let mut name = None;
    let mut function: Option<i32> = None;
    for t in &map.tokens {
        while let Some(scope) = scopes.next_if(|s| (s.line, s.col) <= (t.line, t.col)) {
            name = scope.name;
            function = None;
        }
        let (mut file, mut line, mut col, mut called) = (-1, 0, 0, -1);
        if t.source != NONE {
            file = *interned
                .entry(t.source)
                .or_insert_with(|| files.intern(map.sources[t.source as usize].as_bytes()));
            line = t.source_line.wrapping_add(1);
            col = t.source_col.wrapping_add(1);
            if let Some((line, col)) = name {
                called = *function.get_or_insert_with(|| {
                    map.name_at(line, col)
                        .map_or(-1, |name| functions.intern(name.as_bytes()))
                })
            }
        }
        for field in [t.line, t.col, line, col, file as u32, called as u32] {
            out.extend(field.to_le_bytes())
        }
    }
    for (at, count) in [
        (8, map.tokens.len() as u32),
        (12, files.len()),
        (16, functions.len()),
    ] {
        out[at..at + 4].copy_from_slice(&count.to_le_bytes())
    }
    files.write(&mut out);
    functions.write(&mut out);
    Ok(out)
}

fn layout(data: &[u8]) -> Option<(usize, Table, Table)> {
    if data.len() < HEADER || data[..8] != MAGIC {
        return None;
    }
    let count = u32_at(data, 8);
    let at = HEADER as u64 + u64::from(count) * TOKEN as u64;
    let (files, at) = Table::read(data, at, u32_at(data, 12))?;
    let (functions, _) = Table::read(data, at, u32_at(data, 16))?;
    Some((count as usize, files, functions))
}
pub fn valid(data: &[u8]) -> bool {
    layout(data).is_some()
}

#[derive(Debug, PartialEq)]
pub struct Frame {
    pub file: String,
    pub line: u32,
    pub col: u32,
    pub function: String,
}
pub fn lookup(data: &[u8], line: u32, col: u32) -> Option<Frame> {
    let (count, files, functions) = layout(data)?;
    let field = |i: usize, n: usize| u32_at(data, HEADER + i * TOKEN + n * 4);
    let at = |i: usize| (field(i, 0), field(i, 1));
    let last = search(count, |i| at(i) > (line, col)).checked_sub(1)?;
    let first = search(last, |i| at(i) >= at(last));
    if field(first, 0) < line {
        return None;
    }
    Some(Frame {
        file: files.get(data, field(first, 4) as i32)?,
        line: field(first, 2),
        col: field(first, 3),
        function: functions
            .get(data, field(first, 5) as i32)
            .unwrap_or_default(),
    })
}
