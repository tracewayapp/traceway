//! The line table of a compile unit, its files named by their full path.

use addr2line::gimli::{ColumnType, LineProgramHeader, Reader};

use super::{Dwarf, Slice, Unit};
use crate::symbols::flat::Interner;

/// The source of a run of addresses.
pub struct Row {
    pub start: u64,
    pub end: u64,
    pub file: Option<i32>,
    pub line: i32,
    pub col: i32,
}

pub struct Lines {
    /// By their number in the table, which counts from 1 before DWARF 5.
    files: Vec<Option<i32>>,
    /// By address.
    pub rows: Vec<Row>,
}

impl Lines {
    /// Reads a unit's table and names its files in `paths`; None when it has no table or the
    /// table's header is damaged.
    pub fn read(dwarf: &Dwarf, unit: &Unit, paths: &mut Interner) -> Option<Self> {
        let program = unit.line_program.clone()?;
        let mut lines = Lines {
            files: files(dwarf, unit, program.header(), paths)?,
            rows: vec![],
        };
        let mut rows = program.rows();
        let mut open: Option<Row> = None;
        while let Ok(Some((_, row))) = rows.next_row() {
            if let Some(mut last) = open.take()
                && row.address() > last.start
            {
                last.end = row.address();
                lines.rows.push(last);
            }
            if !row.end_sequence() {
                open = Some(Row {
                    start: row.address(),
                    end: 0,
                    file: lines.file(row.file_index()),
                    line: row.line().map_or(0, |n| n.get() as i32),
                    col: match row.column() {
                        ColumnType::LeftEdge => 0,
                        ColumnType::Column(n) => n.get() as i32,
                    },
                });
            }
        }
        lines.rows.sort_by_key(|row| row.start);
        Some(lines)
    }

    pub fn file(&self, number: u64) -> Option<i32> {
        *self.files.get(usize::try_from(number).ok()?)?
    }

    pub fn at(&self, address: u64) -> Option<&Row> {
        let after = self.rows.partition_point(|row| row.start <= address);
        let row = &self.rows[after.checked_sub(1)?];
        (address < row.end).then_some(row)
    }
}

fn files<'a>(
    dwarf: &Dwarf<'a>,
    unit: &Unit<'a>,
    header: &LineProgramHeader<Slice<'a>>,
    paths: &mut Interner,
) -> Option<Vec<Option<i32>>> {
    let bytes = |text: Slice| text.to_slice().unwrap_or_default().into_owned();
    let text = |value| dwarf.attr_string(unit, value).ok().map(bytes);
    let root = unit.comp_dir.map(bytes).unwrap_or_default();
    // Before DWARF 5 the unit's own directory is left out, and so is the file number 0.
    let old = header.version() < 5;
    let mut directories = vec![];
    let mut files = vec![];
    if old {
        directories.push(root.clone());
        files.push(None);
    }
    for directory in header.include_directories() {
        let directory = text(*directory)?;
        directories.push(if old && !absolute(&directory) {
            join(&root, &directory)
        } else {
            directory
        });
    }
    for file in header.file_names() {
        let mut name = text(file.path_name())?;
        let directory = usize::try_from(file.directory_index())
            .ok()
            .and_then(|index| directories.get(index));
        if old {
            if !absolute(&name) {
                name = join(directory?, &name);
            }
        } else if !directory?.is_empty() && !name.is_empty() {
            name = join(directory?, &name);
        }
        files.push(Some(paths.intern(&name)));
    }
    Some(files)
}

/// The drive letter of a Windows path, and the rest.
fn drive(path: &[u8]) -> (&[u8], &[u8]) {
    match path {
        [c, b':', ..] if c.is_ascii_alphabetic() => path.split_at(2),
        _ => (&[], path),
    }
}

fn absolute(path: &[u8]) -> bool {
    matches!(drive(path).1.first(), Some(b'/' | b'\\'))
}

/// A file below its directory: a Unix path without its `.` and `..`, a Windows path as it is.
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
