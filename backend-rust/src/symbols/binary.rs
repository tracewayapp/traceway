//! Uploaded ELF and Mach-O files: the build they belong to and the debug information inside.

use std::{borrow::Cow, collections::BTreeSet, io::Read};

use addr2line::gimli::{self, DwarfSections, EndianSlice, RunTimeEndian, SectionId};
use flate2::read::ZlibDecoder;
use object::{
    BinaryFormat, CompressionFormat, File, Object, ObjectSection,
    read::macho::{FatArch, MachOFatFile32},
};
use ruzstd::decoding::StreamingDecoder;

type Result<T, E = String> = std::result::Result<T, E>;
type Section<'a> = Cow<'a, [u8]>;

/// Whether `data` starts like a Mach-O file, of one architecture or several.
pub fn is_macho(data: &[u8]) -> bool {
    matches!(
        data.get(..4),
        Some(
            [0xfe, 0xed, 0xfa, 0xce | 0xcf]
                | [0xce | 0xcf, 0xfa, 0xed, 0xfe]
                | [0xca, 0xfe, 0xba, 0xbe]
                | [0xbe, 0xba, 0xfe, 0xca]
        )
    )
}

/// The Mach-O file of each architecture in a dSYM.
fn slices(data: &[u8]) -> Result<Vec<File<'_>>> {
    let slices = if data.starts_with(&[0xca, 0xfe, 0xba, 0xbe]) {
        let fat = MachOFatFile32::parse(data).map_err(|e| format!("reading fat Mach-O: {e}"))?;
        let slices = fat.arches().iter().map(|arch| arch.data(data));
        slices
            .collect::<object::Result<_>>()
            .map_err(|e| format!("reading fat Mach-O: {e}"))?
    } else {
        vec![data]
    };
    let parse = |slice| match File::parse(slice) {
        Ok(file) if file.format() == BinaryFormat::MachO => Ok(file),
        Ok(_) => Err("not a Mach-O file".to_owned()),
        Err(e) => Err(format!("not a Mach-O file: {e}")),
    };
    slices.into_iter().map(parse).collect()
}

fn uuid(file: &File) -> Option<String> {
    file.mach_uuid().ok().flatten().map(hex::encode)
}

/// The UUID of every slice that has one.
pub fn uuids(data: &[u8]) -> Result<BTreeSet<String>> {
    let uuids: BTreeSet<_> = slices(data)?.iter().filter_map(uuid).collect();
    if uuids.is_empty() {
        return Err("no Mach-O slice with an LC_UUID".into());
    }
    Ok(uuids)
}

/// The slice of a dSYM whose UUID is `id`.
pub fn slice<'a>(data: &'a [u8], id: &str) -> Result<File<'a>> {
    slices(data)?
        .into_iter()
        .find(|file| uuid(file).as_deref() == Some(id))
        .ok_or_else(|| "no slice of this build in the dSYM".into())
}

pub fn elf(data: &[u8]) -> Result<File<'_>> {
    match File::parse(data) {
        Ok(file) if file.format() == BinaryFormat::Elf => Ok(file),
        Ok(_) => Err("not an ELF file".into()),
        Err(e) => Err(format!("not an ELF file: {e}")),
    }
}

/// The GNU build ID of an ELF file, empty without a readable one.
pub fn build_id(file: &File) -> String {
    file.build_id()
        .ok()
        .flatten()
        .map(hex::encode)
        .unwrap_or_default()
}

/// Refuses a file that no crash could be symbolicated with.
pub fn check(file: &File) -> Result<()> {
    let sections = dwarf(file)?;
    let dwarf = sections.borrow(|section| EndianSlice::new(section, endian(file)));
    let unreadable = |e: gimli::Error| format!("reading DWARF: {e}");
    let mut headers = dwarf.units();
    let mut units = 0;
    while let Some(header) = headers.next().map_err(unreadable)? {
        dwarf.unit(header).map_err(unreadable)?;
        units += 1;
    }
    if units == 0 {
        return Err("reading DWARF: it has no compilation unit".into());
    }
    if file.symbols().next().is_none() {
        return Err("reading symbols: it has none".into());
    }
    Ok(())
}

pub fn endian(file: &File) -> RunTimeEndian {
    if file.is_little_endian() {
        RunTimeEndian::Little
    } else {
        RunTimeEndian::Big
    }
}

/// The debug sections. A damaged one fails them all: they point into each other, so frames resolved
const MAX_SECTION_BYTES: u64 = 256 << 20;
const MAX_TOTAL_BYTES: u64 = 512 << 20;

/// with a part of them could carry the names of other functions.
pub fn dwarf<'a>(file: &File<'a>) -> Result<DwarfSections<Section<'a>>> {
    let mut total: u64 = 0;
    DwarfSections::load(|id: SectionId| match file.section_by_name(id.name()) {
        Some(section) => contents(&section, &mut total)
            .map_err(|e| format!("reading DWARF: section {}: {e}", id.name())),
        None => Ok(Cow::default()),
    })
}

fn contents<'a>(section: &object::Section<'a, '_>, total: &mut u64) -> Result<Section<'a>> {
    let stored = section.compressed_data().map_err(|e| e.to_string())?;
    let size = match stored.format {
        CompressionFormat::None => stored.data.len() as u64,
        CompressionFormat::Zlib | CompressionFormat::Zstandard => stored.uncompressed_size,
        _ => return Err("unknown compression".into()),
    };
    if size > MAX_SECTION_BYTES {
        return Err(format!(
            "section exceeds maximum uncompressed size ({MAX_SECTION_BYTES} bytes)"
        ));
    }
    *total = total.saturating_add(size);
    if *total > MAX_TOTAL_BYTES {
        return Err(format!(
            "DWARF data exceeds maximum uncompressed size ({MAX_TOTAL_BYTES} bytes)"
        ));
    }
    match stored.format {
        CompressionFormat::None => Ok(stored.data.into()),
        CompressionFormat::Zlib => inflate(stored.data, stored.uncompressed_size),
        CompressionFormat::Zstandard => unpack_zstd(stored.data, stored.uncompressed_size),
        _ => Err("unknown compression".into()),
    }
    .map(Cow::from)
}

// Both read one byte past the declared size: that finds a longer section, and makes zlib verify its
// checksum. The size comes from the file, so nothing is allocated for it up front.

fn inflate(data: &[u8], size: u64) -> Result<Vec<u8>> {
    let mut out = vec![];
    ZlibDecoder::new(data)
        .take(size.saturating_add(1))
        .read_to_end(&mut out)
        .map_err(|e| format!("damaged zlib data: {e}"))?;
    whole(out, size)
}

fn unpack_zstd(mut data: &[u8], size: u64) -> Result<Vec<u8>> {
    let mut out = vec![];
    while !data.is_empty() && out.len() as u64 <= size {
        let left = size.saturating_add(1) - out.len() as u64;
        StreamingDecoder::new(&mut data)
            .map_err(|e| format!("damaged zstd data: {e}"))?
            .take(left)
            .read_to_end(&mut out)
            .map_err(|e| format!("damaged zstd data: {e}"))?;
    }
    whole(out, size)
}

fn whole(out: Vec<u8>, size: u64) -> Result<Vec<u8>> {
    if out.len() as u64 != size {
        return Err(format!("it does not unpack to its {size} bytes"));
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use std::io::Write;

    use super::*;

    fn zlib(data: &[u8]) -> Vec<u8> {
        let mut encoder = flate2::write::ZlibEncoder::new(vec![], flate2::Compression::default());
        encoder.write_all(data).unwrap();
        encoder.finish().unwrap()
    }

    #[test]
    fn only_a_whole_section_is_read() {
        let section: Vec<u8> = (0..5000u32).flat_map(u32::to_le_bytes).collect();
        let size = section.len() as u64;
        let packed = zlib(&section);
        assert_eq!(inflate(&packed, size).unwrap(), section);

        assert!(inflate(&packed[..packed.len() / 2], size).is_err(), "cut");
        assert!(inflate(&packed, size + 1).is_err(), "shorter than declared");
        assert!(inflate(&packed, size - 1).is_err(), "longer than declared");
        assert!(inflate(&packed, u64::MAX).is_err(), "absurd size");
        assert!(inflate(b"\x78\x9c\xff\xff", size).is_err(), "not deflate");
        let mut wrong = packed;
        *wrong.last_mut().unwrap() ^= 1;
        assert!(inflate(&wrong, size).is_err(), "wrong checksum");
    }

    #[test]
    fn zstd_sections_may_have_several_frames() {
        // A frame of one raw block of three bytes.
        let frame = b"\x28\xb5\x2f\xfd\x20\x03\x19\x00\x00abc";
        let two = frame.repeat(2);
        assert_eq!(unpack_zstd(&two, 6).unwrap(), b"abcabc");
        assert!(unpack_zstd(&two, 5).is_err());
        assert!(unpack_zstd(&two, 7).is_err());
        assert!(unpack_zstd(&two[..two.len() - 2], 6).is_err());
        assert!(unpack_zstd(b"\0\0\0\0", 6).is_err());
    }
}
