//! The DWARF of a dSYM or a Dart symbols file compiled into Go's index: one entry per run of
//! addresses with the same frames, the innermost function first.

use super::flat::{Interner, Table, search, u32_at, u64_at};
use addr2line::gimli::{
    self, AbbreviationsCacheStrategy, AttributeValue, DebugInfoOffset, EndianSlice, Reader,
    RunTimeEndian, UnitOffset,
};
use std::collections::HashMap;

const HEADER: usize = 48;
const ENTRY: usize = 24;
const FRAME: usize = 16;
const MAX_INLINE: usize = 64;
/// How far a function's name is looked for along its origins and declarations.
const MAX_ORIGINS: usize = 64;

type Slice<'a> = EndianSlice<'a, RunTimeEndian>;
type Dwarf<'a> = gimli::Dwarf<Slice<'a>>;
type Unit<'a> = gimli::Unit<Slice<'a>>;
type Entry<'s, 'a> = gimli::DebuggingInformationEntry<'s, 's, Slice<'a>>;

/// A function, inlined call or block with code, and where its subtree ends in the list of them.
struct Node {
    offset: UnitOffset,
    function: bool,
    ranges: Vec<(u64, u64)>,
    end: usize,
    call: [i64; 3],
}
#[derive(Clone, Copy)]
struct Row {
    start: u64,
    end: u64,
    file: i32,
    line: i32,
    col: i32,
}
/// File, line, column and function, the file still as the compiler wrote it.
type Frame = [i32; 4];

/// What an index says of the binary itself: its magic and version, its two load addresses and
/// the build it belongs to.
pub struct Image<'a> {
    pub magic: [u8; 8],
    pub bases: [u64; 2],
    pub id: &'a str,
    pub path: fn(&str) -> String,
}

struct Builder<'a> {
    dwarf: &'a Dwarf<'a>,
    units: Vec<Unit<'a>>,
    names: HashMap<DebugInfoOffset, i32>,
    /// File names as the line tables have them, and the index of each once normalized.
    paths: Interner,
    files: Interner,
    functions: Interner,
    normalized: HashMap<i32, i32>,
    entries: Vec<(u64, u64, u32, u32)>,
    frames: Vec<Frame>,
}

pub fn build(dwarf: &mut Dwarf, image: Image) -> Result<Vec<u8>, String> {
    dwarf.populate_abbreviations_cache(AbbreviationsCacheStrategy::Duplicates);
    let mut builder = Builder {
        dwarf,
        units: vec![],
        names: HashMap::new(),
        paths: Interner::default(),
        files: Interner::default(),
        functions: Interner::default(),
        normalized: HashMap::new(),
        entries: vec![],
        frames: vec![],
    };
    let mut headers = dwarf.units();
    while let Ok(Some(header)) = headers.next() {
        builder.units.push(
            dwarf
                .unit(header)
                .map_err(|e| format!("reading DWARF: {e}"))?,
        )
    }
    for unit in 0..builder.units.len() {
        builder.unit(unit, image.path);
    }
    Ok(builder.finish(image))
}

impl<'a> Builder<'a> {
    /// Adds a compile unit's entries. A unit Go's reader refuses adds none.
    fn unit(&mut self, index: usize, path: fn(&str) -> String) -> Option<()> {
        let (nodes, functions, mut bounds) = self.scan(&self.units[index])?;
        if functions.is_empty() {
            return None;
        }
        let (files, rows) = self.lines(index)?;
        bounds.extend(rows.iter().flat_map(|r| [r.start, r.end]));
        bounds.sort_unstable();
        bounds.dedup();
        let mut last: Option<Vec<Frame>> = None;
        let mut chain = vec![];
        for pair in bounds.windows(2) {
            let (start, end) = (pair[0], pair[1]);
            let root = functions
                .partition_point(|f| f.0 <= start)
                .checked_sub(1)
                .map(|i| functions[i])
                .filter(|f| start < f.1);
            chain.clear();
            if let Some((_, _, root)) = root {
                descend(&nodes, root, start, &mut chain)
            }
            if chain.is_empty() {
                last = None;
                continue;
            }
            let row = rows
                .partition_point(|r| r.start <= start)
                .checked_sub(1)
                .map(|i| rows[i])
                .filter(|r| start < r.end);
            let none = self.paths.intern(b"");
            let mut place = row.map_or([none, 0, 0], |r| [r.file, r.line, r.col]);
            let mut frames = vec![];
            for node in chain.iter().rev().take(MAX_INLINE) {
                let node: &Node = &nodes[*node];
                let name = self.name(index, node.offset);
                frames.push([place[0], place[1], place[2], name]);
                let file = usize::try_from(node.call[0])
                    .ok()
                    .and_then(|i| files.get(i).copied().flatten())
                    .unwrap_or(none);
                place = [file, node.call[1] as i32, node.call[2] as i32]
            }
            if last.as_ref() == Some(&frames)
                && let Some(entry) = self.entries.last_mut().filter(|e| e.1 == start)
            {
                entry.1 = end;
                continue;
            }
            let first = self.frames.len() as u32;
            for frame in &frames {
                let raw = frame[0];
                let file = *self.normalized.entry(raw).or_insert_with(|| {
                    let name = String::from_utf8_lossy(self.paths.get(raw)).into_owned();
                    self.files.intern(path(&name).as_bytes())
                });
                self.frames.push([file, frame[1], frame[2], frame[3]])
            }
            self.entries.push((start, end, first, frames.len() as u32));
            last = Some(frames)
        }
        Some(())
    }

    /// The code of a compile unit: its nested functions and blocks, its top-level functions by
    /// address, and every address where one begins or ends.
    #[allow(clippy::type_complexity)]
    fn scan(&self, unit: &Unit<'a>) -> Option<(Vec<Node>, Vec<(u64, u64, usize)>, Vec<u64>)> {
        let mut entries = unit.entries_raw(None).ok()?;
        let root = entries.read_abbreviation().ok()??;
        if root.tag() != gimli::DW_TAG_compile_unit || !root.has_children() {
            return None;
        }
        entries.skip_attributes(root.attributes()).ok()?;
        let (mut nodes, mut functions, mut bounds) = (Vec::<Node>::new(), vec![], vec![]);
        // Of each open entry, its node when an address can be looked up inside it.
        let mut open: Vec<Option<usize>> = vec![];
        while !entries.is_empty() {
            let offset = entries.next_offset();
            let Ok(abbrev) = entries.read_abbreviation() else {
                break;
            };
            let Some(abbrev) = abbrev else {
                match open.pop() {
                    None => break,
                    Some(Some(node)) => nodes[node].end = nodes.len(),
                    Some(None) => {}
                }
                continue;
            };
            let function = matches!(
                abbrev.tag(),
                gimli::DW_TAG_subprogram | gimli::DW_TAG_inlined_subroutine
            );
            let block = abbrev.tag() == gimli::DW_TAG_lexical_block;
            let mut node = None;
            if function || block {
                let (mut low, mut high, mut listed) = (None, None, None);
                let mut call = [0; 3];
                let mut read = || -> gimli::Result<()> {
                    for spec in abbrev.attributes() {
                        let attr = entries.read_attribute(*spec)?;
                        match attr.name() {
                            gimli::DW_AT_low_pc => {
                                low = self.dwarf.attr_address(unit, attr.value())?
                            }
                            gimli::DW_AT_high_pc => high = Some(attr.value()),
                            gimli::DW_AT_ranges => listed = Some(attr.value()),
                            gimli::DW_AT_call_file => call[0] = constant(attr.raw_value()),
                            gimli::DW_AT_call_line => call[1] = constant(attr.raw_value()),
                            gimli::DW_AT_call_column => call[2] = constant(attr.raw_value()),
                            _ => {}
                        }
                    }
                    Ok(())
                };
                if read().is_err() {
                    break;
                }
                let ranges = self.ranges(unit, low, high, listed);
                if function {
                    for range in &ranges {
                        bounds.extend([range.0, range.1])
                    }
                }
                let top = open.is_empty();
                if top && abbrev.tag() == gimli::DW_TAG_subprogram
                    || matches!(open.last(), Some(Some(_)))
                {
                    if top {
                        functions.extend(ranges.iter().map(|r| (r.0, r.1, nodes.len())))
                    }
                    node = Some(nodes.len());
                    nodes.push(Node {
                        offset,
                        function,
                        ranges,
                        end: nodes.len() + 1,
                        call,
                    })
                }
            } else if entries.skip_attributes(abbrev.attributes()).is_err() {
                break;
            }
            if abbrev.has_children() {
                open.push(node)
            }
        }
        let total = nodes.len();
        open.into_iter()
            .flatten()
            .for_each(|n| nodes[n].end = total);
        functions.sort_by_key(|f| f.0);
        Some((nodes, functions, bounds))
    }

    fn ranges(
        &self,
        unit: &Unit<'a>,
        low: Option<u64>,
        high: Option<AttributeValue<Slice<'a>>>,
        listed: Option<AttributeValue<Slice<'a>>>,
    ) -> Vec<(u64, u64)> {
        let mut out = vec![];
        if let (Some(low), Some(high)) = (low, high) {
            match high.udata_value() {
                Some(size) => out.push((low, low.wrapping_add(size))),
                None => out.extend(
                    self.dwarf
                        .attr_address(unit, high)
                        .ok()
                        .flatten()
                        .map(|high| (low, high)),
                ),
            }
        }
        if let Some(listed) = listed {
            let read = || -> gimli::Result<Vec<(u64, u64)>> {
                let mut found = vec![];
                if let Some(mut ranges) = self.dwarf.attr_ranges(unit, listed)? {
                    while let Some(range) = ranges.next()? {
                        found.push((range.begin, range.end))
                    }
                }
                Ok(found)
            };
            match read() {
                Ok(found) => out.extend(found),
                Err(_) => return vec![],
            }
        }
        out.retain(|r| r.1 > r.0);
        out
    }

    /// The unit's files by their number, and its line table by address.
    #[allow(clippy::type_complexity)]
    fn lines(&mut self, index: usize) -> Option<(Vec<Option<i32>>, Vec<Row>)> {
        let unit = &self.units[index];
        let program = unit.line_program.clone()?;
        let header = program.header();
        let text = |value| {
            self.dwarf
                .attr_string(unit, value)
                .ok()
                .map(|s| s.to_slice().unwrap_or_default().into_owned())
        };
        let root = unit
            .comp_dir
            .map(|d| d.to_slice().unwrap_or_default().into_owned())
            .unwrap_or_default();
        let old = header.version() < 5;
        let mut directories = vec![];
        if old {
            directories.push(root.clone());
        }
        for directory in header.include_directories() {
            let directory = text(*directory)?;
            directories.push(if old && !absolute(&directory) {
                join(&root, &directory)
            } else {
                directory
            })
        }
        let mut files = vec![];
        if old {
            files.push(None)
        }
        for file in header.file_names() {
            let mut name = text(file.path_name())?;
            let directory = usize::try_from(file.directory_index())
                .ok()
                .and_then(|i| directories.get(i));
            if old {
                if !absolute(&name) {
                    name = join(directory?, &name)
                }
            } else if let Some(directory) =
                Some(directory?).filter(|d| !d.is_empty() && !name.is_empty())
            {
                name = join(directory, &name)
            }
            files.push(Some(self.paths.intern(&name)))
        }
        let empty = self.paths.intern(b"");
        let mut rows = program.rows();
        let mut out: Vec<Row> = vec![];
        let mut open: Option<Row> = None;
        while let Ok(Some((_, row))) = rows.next_row() {
            if let Some(mut last) = open.take()
                && row.address() > last.start
            {
                last.end = row.address();
                out.push(last)
            }
            if !row.end_sequence() {
                let file = usize::try_from(row.file_index())
                    .ok()
                    .and_then(|i| files.get(i).copied().flatten());
                open = Some(Row {
                    start: row.address(),
                    end: 0,
                    file: file.unwrap_or(empty),
                    line: row.line().map_or(0, |n| n.get() as i32),
                    col: match row.column() {
                        gimli::ColumnType::LeftEdge => 0,
                        gimli::ColumnType::Column(n) => n.get() as i32,
                    },
                })
            }
        }
        out.sort_by_key(|r| r.start);
        Some((files, out))
    }

    fn name(&mut self, unit: usize, offset: UnitOffset) -> i32 {
        let unit = &self.units[unit];
        let Some(at) = offset.to_debug_info_offset(&unit.header) else {
            return self.functions.intern(b"<unknown>");
        };
        if let Some(name) = self.names.get(&at) {
            return *name;
        }
        let name = self.name_of(at);
        let name = self.functions.intern(&name.unwrap_or(b"<unknown>".into()));
        self.names.insert(at, name);
        name
    }
    /// Its own name, else that of its abstract origin, else that of its declaration. The
    /// number of hops is bounded, since the entries of a damaged file can form a circle.
    fn name_of(&self, mut at: DebugInfoOffset) -> Option<Vec<u8>> {
        for _ in 0..MAX_ORIGINS {
            let (unit, entry) = self.entry(at)?;
            if let Ok(Some(name)) = entry.attr_value(gimli::DW_AT_name)
                && let Ok(name) = self.dwarf.attr_string(unit, name)
                && !name.is_empty()
            {
                return Some(name.slice().to_vec());
            }
            at = [gimli::DW_AT_abstract_origin, gimli::DW_AT_specification]
                .into_iter()
                .find_map(|attr| {
                    let at = match entry.attr_value(attr).ok()?? {
                        AttributeValue::UnitRef(offset) => {
                            offset.to_debug_info_offset(&unit.header)?
                        }
                        AttributeValue::DebugInfoRef(offset) => offset,
                        _ => return None,
                    };
                    self.entry(at).map(|_| at)
                })?;
        }
        None
    }
    fn entry(&self, at: DebugInfoOffset) -> Option<(&Unit<'a>, Entry<'_, 'a>)> {
        let after = self.units.partition_point(|u| {
            u.header
                .offset()
                .as_debug_info_offset()
                .is_some_and(|o| o <= at)
        });
        let unit = &self.units[after.checked_sub(1)?];
        let entry = unit.entry(at.to_unit_offset(&unit.header)?).ok()?;
        Some((unit, entry))
    }

    fn finish(mut self, image: Image) -> Vec<u8> {
        self.entries.sort_by_key(|e| e.0);
        let mut out = Vec::with_capacity(
            HEADER + self.entries.len() * ENTRY + self.frames.len() * FRAME + image.id.len(),
        );
        out.extend(image.magic);
        image.bases.iter().for_each(|b| out.extend(b.to_le_bytes()));
        for count in [
            self.entries.len() as u32,
            self.frames.len() as u32,
            self.files.len(),
            self.functions.len(),
            image.id.len() as u32,
            0,
        ] {
            out.extend(count.to_le_bytes())
        }
        for (start, end, first, count) in self.entries {
            out.extend(start.to_le_bytes());
            out.extend(end.to_le_bytes());
            out.extend(first.to_le_bytes());
            out.extend(count.to_le_bytes())
        }
        for field in self.frames.iter().flatten() {
            out.extend(field.to_le_bytes())
        }
        self.files.write(&mut out);
        self.functions.write(&mut out);
        out.extend(image.id.as_bytes());
        out
    }
}

fn constant(value: AttributeValue<Slice>) -> i64 {
    value
        .udata_value()
        .map(|n| n as i64)
        .or_else(|| value.sdata_value())
        .unwrap_or(0)
}

/// The functions around an address inside `node`, the outermost first.
fn descend(nodes: &[Node], mut node: usize, at: u64, chain: &mut Vec<usize>) {
    let mut end = node + 1;
    while node < end {
        let n = &nodes[node];
        if n.ranges.iter().any(|r| (r.0..r.1).contains(&at)) {
            if n.function {
                chain.push(node)
            }
            (node, end) = (node + 1, n.end)
        } else {
            node = n.end
        }
    }
}

fn drive(path: &[u8]) -> (&[u8], &[u8]) {
    match path {
        [c, b':', ..] if c.is_ascii_alphabetic() => path.split_at(2),
        _ => (&[], path),
    }
}
fn absolute(path: &[u8]) -> bool {
    matches!(drive(path).1.first(), Some(b'/' | b'\\'))
}
/// debug/dwarf's pathJoin: a cleaned Unix path, or a DOS path left as it is.
fn join(directory: &[u8], file: &[u8]) -> Vec<u8> {
    if directory.is_empty() {
        return file.to_vec();
    }
    let (volume, directory) = drive(directory);
    if volume.is_empty() {
        return clean(&[directory, b"/", file].concat());
    }
    let (other, file) = drive(file);
    if !other.is_empty() && !other.eq_ignore_ascii_case(volume) {
        return [other, file].concat();
    }
    let separator: &[u8] = match directory {
        [] | [.., b'/' | b'\\'] => b"",
        [b'/', ..] => b"/",
        _ => b"\\",
    };
    [volume, directory, separator, file].concat()
}
/// path.Clean
fn clean(path: &[u8]) -> Vec<u8> {
    let rooted = path.starts_with(b"/");
    let mut parts: Vec<&[u8]> = vec![];
    for part in path.split(|c| *c == b'/') {
        match part {
            b"" | b"." => {}
            b".." if parts.last().is_some_and(|p| *p != b"..") => {
                parts.pop();
            }
            b".." if rooted => {}
            _ => parts.push(part),
        }
    }
    let joined = parts.join(&b'/');
    match (rooted, joined.is_empty()) {
        (true, _) => [b"/", &joined[..]].concat(),
        (false, true) => b".".into(),
        _ => joined,
    }
}

struct Layout {
    entries: usize,
    frames: usize,
    frame_count: u32,
    files: Table,
    functions: Table,
}
fn layout(data: &[u8], magic: [u8; 8]) -> Option<Layout> {
    if data.len() < HEADER || data[..8] != magic {
        return None;
    }
    let (entries, frame_count) = (u32_at(data, 24), u32_at(data, 28));
    let frames = HEADER as u64 + u64::from(entries) * ENTRY as u64;
    let at = frames + u64::from(frame_count) * FRAME as u64;
    let (files, at) = Table::read(data, at, u32_at(data, 32))?;
    let (functions, _) = Table::read(data, at, u32_at(data, 36))?;
    Some(Layout {
        entries: entries as usize,
        frames: frames as usize,
        frame_count,
        files,
        functions,
    })
}
pub fn valid(data: &[u8], magic: [u8; 8]) -> bool {
    layout(data, magic).is_some()
}

/// One of the image's two load addresses; zero when the file did not name it.
pub fn base(data: &[u8], second: bool) -> u64 {
    if data.len() < HEADER {
        return 0;
    }
    u64_at(data, if second { 16 } else { 8 })
}
/// The frames at an address, printed as `function (file:line:col)`.
pub fn lookup(data: &[u8], magic: [u8; 8], at: u64) -> Vec<String> {
    let Some(l) = layout(data, magic) else {
        return vec![];
    };
    let entry = |i: usize| HEADER + i * ENTRY;
    let Some(i) = search(l.entries, |i| u64_at(data, entry(i)) > at).checked_sub(1) else {
        return vec![];
    };
    let (first, count) = (u32_at(data, entry(i) + 16), u32_at(data, entry(i) + 20));
    if at >= u64_at(data, entry(i) + 8)
        || u64::from(first) + u64::from(count) > u64::from(l.frame_count)
    {
        return vec![];
    }
    (first..first + count)
        .map(|i| {
            let field = |n: usize| u32_at(data, l.frames + i as usize * FRAME + n * 4) as i32;
            let mut place = l.files.get(data, field(0)).unwrap_or_default();
            let function = l.functions.get(data, field(3)).unwrap_or_default();
            if field(1) > 0 {
                place.push_str(&format!(":{}", field(1)));
                if field(2) > 0 {
                    place.push_str(&format!(":{}", field(2)))
                }
            }
            format!("{function} ({place})")
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use addr2line::gimli::{DwarfSections, SectionId};

    fn index(abbrev: &[u8], info: &[u8], line: &[u8]) -> Vec<u8> {
        let sections = DwarfSections::load(|id| {
            Ok::<_, ()>(match id {
                SectionId::DebugAbbrev => abbrev.to_vec(),
                SectionId::DebugInfo => info.to_vec(),
                SectionId::DebugLine => line.to_vec(),
                _ => vec![],
            })
        })
        .unwrap();
        let mut dwarf = sections.borrow(|data| EndianSlice::new(data, RunTimeEndian::Little));
        let image = Image {
            magic: *b"TWIO\x01\0\0\0",
            bases: [0, 0],
            id: "",
            path: str::to_owned,
        };
        build(&mut dwarf, image).unwrap()
    }
    fn unit(entries: &[u8]) -> Vec<u8> {
        let mut out = (7 + entries.len() as u32).to_le_bytes().to_vec();
        out.extend([4, 0, 0, 0, 0, 0, 8]);
        out.extend(entries);
        out
    }
    fn line() -> Vec<u8> {
        let header = [
            1, 1, 1, 0xfb, 14, 13, 0, 1, 1, 1, 1, 0, 0, 0, 1, 0, 0, 1, 0, b'a', b'.', b'c', 0, 0,
            0, 0, 0,
        ];
        let mut body = vec![4, 0, header.len() as u8, 0, 0, 0];
        body.extend(header);
        body.extend([0, 9, 2, 0, 0x10, 0, 0, 0, 0, 0, 0]);
        body.extend([3, 6, 1, 2, 16, 0, 1, 1]);
        let mut out = (body.len() as u32).to_le_bytes().to_vec();
        out.extend(body);
        out
    }
    const CODE: [u8; 12] = [0, 0x10, 0, 0, 0, 0, 0, 0, 16, 0, 0, 0];

    #[test]
    fn a_unit_without_children_does_not_hide_the_next_one() {
        let abbrev = [
            1, 0x11, 0, 0, 0, 2, 0x11, 1, 0x10, 0x17, 0, 0, 3, 0x2e, 0, 0x03, 0x08, 0x11, 0x01,
            0x12, 0x06, 0, 0, 0,
        ];
        let mut info = unit(&[1]);
        info.extend(unit(
            &[&[2, 0, 0, 0, 0, 3, b'b', b'u', b'y', 0], &CODE[..], &[0]].concat(),
        ));
        let index = index(&abbrev, &info, &line());
        assert_eq!(u32_at(&index, 24), 1);
        assert!(index.windows(3).any(|w| w == b"buy"));
    }

    /// Both references lead back to the entry, so following each of them at every hop would
    /// never end.
    #[test]
    fn names_that_form_a_circle_are_unknown() {
        let abbrev = [
            1, 0x11, 1, 0x10, 0x17, 0, 0, 2, 0x2e, 0, 0x31, 0x13, 0x47, 0x13, 0x11, 0x01, 0x12,
            0x06, 0, 0, 0,
        ];
        let own = [16, 0, 0, 0];
        let info = unit(&[&[1, 0, 0, 0, 0, 2], &own[..], &own, &CODE, &[0]].concat());
        let index = index(&abbrev, &info, &line());
        assert!(index.windows(9).any(|w| w == b"<unknown>"));
    }
}
