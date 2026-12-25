//! Compiles an index from DWARF.

use std::collections::HashMap;

use addr2line::gimli::{
    self, AbbreviationsCacheStrategy, AttributeValue, DebugInfoOffset, UnitOffset,
};

use super::{Dwarf, ENTRY, FRAME, HEADER, Image, Slice, Unit, lines::Lines, scan::Code};
use crate::symbols::flat::Interner;

const MAX_INLINE: usize = 64;
/// How far a function's name is looked for along its origins and declarations.
const MAX_ORIGINS: usize = 64;

type Die<'s, 'a> = gimli::DebuggingInformationEntry<'s, 's, Slice<'a>>;

/// File, line, column and function, the file still as the compiler wrote it.
type Frame = [i32; 4];

/// A run of addresses, and which of the frames are its own.
struct Entry {
    start: u64,
    end: u64,
    first: u32,
    count: u32,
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
    entries: Vec<Entry>,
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
    /// Adds a compile unit's entries; none without functions or a line table that reads.
    fn unit(&mut self, index: usize, path: fn(&str) -> String) -> Option<()> {
        let code = Code::read(self.dwarf, &self.units[index])?;
        let lines = Lines::read(self.dwarf, &self.units[index], &mut self.paths)?;
        let mut bounds = code.bounds.clone();
        bounds.extend(lines.rows.iter().flat_map(|row| [row.start, row.end]));
        bounds.sort_unstable();
        bounds.dedup();
        let mut last = vec![];
        for pair in bounds.windows(2) {
            let (start, end) = (pair[0], pair[1]);
            let frames = self.frames_at(index, &code, &lines, start);
            if !frames.is_empty() {
                match self.entries.last_mut().filter(|entry| entry.end == start) {
                    Some(entry) if frames == last => entry.end = end,
                    _ => self.add(start, end, &frames, path),
                }
            }
            last = frames;
        }
        Some(())
    }

    /// The functions around an address, the innermost first, each where the next one is called.
    fn frames_at(&mut self, unit: usize, code: &Code, lines: &Lines, address: u64) -> Vec<Frame> {
        let unnamed = self.paths.intern(b"");
        let mut place = lines.at(address).map_or([unnamed, 0, 0], |row| {
            [row.file.unwrap_or(unnamed), row.line, row.col]
        });
        let mut frames = vec![];
        for node in code.around(address).into_iter().rev().take(MAX_INLINE) {
            let [file, line, col] = place;
            frames.push([file, line, col, self.name(unit, node.offset)]);
            let [file, line, col] = node.call;
            let file = u64::try_from(file).ok().and_then(|n| lines.file(n));
            place = [file.unwrap_or(unnamed), line as i32, col as i32];
        }
        frames
    }

    fn add(&mut self, start: u64, end: u64, frames: &[Frame], path: fn(&str) -> String) {
        self.entries.push(Entry {
            start,
            end,
            first: self.frames.len() as u32,
            count: frames.len() as u32,
        });
        for [raw, line, col, function] in frames {
            let file = *self.normalized.entry(*raw).or_insert_with(|| {
                let name = String::from_utf8_lossy(self.paths.get(*raw)).into_owned();
                self.files.intern(path(&name).as_bytes())
            });
            self.frames.push([file, *line, *col, *function]);
        }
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

    fn entry(&self, at: DebugInfoOffset) -> Option<(&Unit<'a>, Die<'_, 'a>)> {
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
        self.entries.sort_by_key(|entry| entry.start);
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
        for entry in self.entries {
            out.extend(entry.start.to_le_bytes());
            out.extend(entry.end.to_le_bytes());
            out.extend(entry.first.to_le_bytes());
            out.extend(entry.count.to_le_bytes());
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

#[cfg(test)]
mod tests {
    use addr2line::gimli::{DwarfSections, EndianSlice, RunTimeEndian, SectionId};

    use super::{Image, build};
    use crate::symbols::flat::u32_at;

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
