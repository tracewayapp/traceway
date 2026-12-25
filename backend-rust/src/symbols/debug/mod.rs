//! The `.tw` index compiled from the DWARF of a dSYM or a Dart symbols file: one entry per run of
//! addresses with the same frames, the innermost function first.

mod build;
mod lines;
mod scan;

pub use build::build;

use addr2line::gimli::{self, EndianSlice, RunTimeEndian};

use super::flat::{Table, search, u32_at, u64_at};

const HEADER: usize = 48;
const ENTRY: usize = 24;
const FRAME: usize = 16;

/// The first bytes of an index: its kind and the version of its format.
pub type Magic = [u8; 8];

type Slice<'a> = EndianSlice<'a, RunTimeEndian>;
type Dwarf<'a> = gimli::Dwarf<Slice<'a>>;
type Unit<'a> = gimli::Unit<Slice<'a>>;

/// What an index says of the binary itself: its magic and version, its two load addresses and
/// the build it belongs to.
pub struct Image<'a> {
    pub magic: Magic,
    pub bases: [u64; 2],
    pub id: &'a str,
    pub path: fn(&str) -> String,
}

struct Layout {
    entries: usize,
    frames: usize,
    frame_count: u32,
    files: Table,
    functions: Table,
}
fn layout(data: &[u8], magic: Magic) -> Option<Layout> {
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
pub fn valid(data: &[u8], magic: Magic) -> bool {
    layout(data, magic).is_some()
}

/// The image's two load addresses, each zero when the file did not name it.
pub fn bases(data: &[u8]) -> [u64; 2] {
    if data.len() < HEADER {
        return [0; 2];
    }
    [u64_at(data, 8), u64_at(data, 16)]
}

/// The frames at an address, printed as `function (file:line:col)`.
pub fn lookup(data: &[u8], magic: Magic, at: u64) -> Vec<String> {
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
