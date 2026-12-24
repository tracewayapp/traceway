//! What dart.ReadBuildID learns from a file: debug/elf's NewFile, Section.Data, DWARF (with
//! its relocations and debug/dwarf's New) and Symbols, so a file Go refuses is refused with
//! Go's words, and the build ID it reads.

use std::io::Read;

const EOF: &str = "EOF";
const SHORT: &str = "unexpected EOF";

fn string_name(i: u32, names: &[(u32, &str)]) -> String {
    if let Some((_, s)) = names.iter().find(|n| n.0 == i) {
        return s.to_string();
    }
    match names.iter().rev().find(|n| n.0 < i) {
        Some((v, s)) => format!("{s}+{}", i - v),
        None => i.to_string(),
    }
}

const SECTION_TYPES: &[(u32, &str)] = &[
    (0, "SHT_NULL"),
    (1, "SHT_PROGBITS"),
    (2, "SHT_SYMTAB"),
    (3, "SHT_STRTAB"),
    (4, "SHT_RELA"),
    (5, "SHT_HASH"),
    (6, "SHT_DYNAMIC"),
    (7, "SHT_NOTE"),
    (8, "SHT_NOBITS"),
    (9, "SHT_REL"),
    (10, "SHT_SHLIB"),
    (11, "SHT_DYNSYM"),
    (14, "SHT_INIT_ARRAY"),
    (15, "SHT_FINI_ARRAY"),
    (16, "SHT_PREINIT_ARRAY"),
    (17, "SHT_GROUP"),
    (18, "SHT_SYMTAB_SHNDX"),
    (0x60000000, "SHT_LOOS"),
    (0x6ffffff5, "SHT_GNU_ATTRIBUTES"),
    (0x6ffffff6, "SHT_GNU_HASH"),
    (0x6ffffff7, "SHT_GNU_LIBLIST"),
    (0x6ffffffd, "SHT_GNU_VERDEF"),
    (0x6ffffffe, "SHT_GNU_VERNEED"),
    (0x6fffffff, "SHT_GNU_VERSYM"),
    (0x70000000, "SHT_LOPROC"),
    (0x7000002a, "SHT_MIPS_ABIFLAGS"),
    (0x7fffffff, "SHT_HIPROC"),
    (0x80000000, "SHT_LOUSER"),
    (0xffffffff, "SHT_HIUSER"),
];

const COMPRESSION: &[(u32, &str)] = &[
    (1, "COMPRESS_ZLIB"),
    (2, "COMPRESS_ZSTD"),
    (0x60000000, "COMPRESS_LOOS"),
    (0x6fffffff, "COMPRESS_HIOS"),
    (0x70000000, "COMPRESS_LOPROC"),
    (0x7fffffff, "COMPRESS_HIPROC"),
];

fn format_error(off: i64, msg: &str, val: Option<String>) -> String {
    match val {
        Some(v) => format!("{msg} '{v}' in record at byte {off:#x}"),
        None => format!("{msg} in record at byte {off:#x}"),
    }
}

#[derive(Clone, Copy)]
struct Order(bool);

impl Order {
    fn u16(self, b: &[u8]) -> u16 {
        let a = [b[0], b[1]];
        if self.0 {
            u16::from_be_bytes(a)
        } else {
            u16::from_le_bytes(a)
        }
    }
    fn u32(self, b: &[u8]) -> u32 {
        let a = b[..4].try_into().unwrap();
        if self.0 {
            u32::from_be_bytes(a)
        } else {
            u32::from_le_bytes(a)
        }
    }
    fn u64(self, b: &[u8]) -> u64 {
        let a = b[..8].try_into().unwrap();
        if self.0 {
            u64::from_be_bytes(a)
        } else {
            u64::from_le_bytes(a)
        }
    }
    fn put32(self, b: &mut [u8], v: u32) {
        b[..4].copy_from_slice(&if self.0 {
            v.to_be_bytes()
        } else {
            v.to_le_bytes()
        })
    }
    fn put64(self, b: &mut [u8], v: u64) {
        b[..8].copy_from_slice(&if self.0 {
            v.to_be_bytes()
        } else {
            v.to_le_bytes()
        })
    }
}

/// The bytes of `data` an io.SectionReader over [off, off+size) can read.
fn window(data: &[u8], off: u64, size: u64) -> &[u8] {
    let start = (off as usize).min(data.len());
    let end = off.saturating_add(size).min(data.len() as u64) as usize;
    &data[start..end.max(start)]
}

/// ReadAt at `off` for `n` bytes: everything or EOF.
fn read_at(data: &[u8], off: u64, n: u64) -> Result<&[u8], String> {
    let end = off
        .checked_add(n)
        .filter(|&e| e <= data.len() as u64)
        .ok_or(EOF)?;
    Ok(&data[off as usize..end as usize])
}

#[derive(Clone)]
struct Section {
    name: String,
    kind: u32,
    flags: u64,
    offset: u64,
    file_size: u64,
    size: u64,
    link: u32,
    info: u32,
    compression: u32,
    compression_offset: u64,
}

struct File<'a> {
    data: &'a [u8],
    class64: bool,
    order: Order,
    kind: u16,
    machine: u16,
    sections: Vec<Section>,
}

const SHF_ALLOC: u64 = 2;
const SHF_COMPRESSED: u64 = 0x800;

fn new_file(r: &[u8]) -> Result<File<'_>, String> {
    let ident = r
        .get(..16)
        .ok_or_else(|| format_error(0, "cannot read ELF identifier", Some(EOF.into())))?;
    if &ident[..4] != b"\x7fELF" {
        return Err(format_error(
            0,
            "bad magic number",
            Some(format!(
                "[{} {} {} {}]",
                ident[0], ident[1], ident[2], ident[3]
            )),
        ));
    }
    let class64 = match ident[4] {
        1 => false,
        2 => true,
        c => {
            let names = [(0, "ELFCLASSNONE"), (1, "ELFCLASS32"), (2, "ELFCLASS64")];
            return Err(format_error(
                0,
                "unknown ELF class",
                Some(string_name(c.into(), &names)),
            ));
        }
    };
    let order = match ident[5] {
        1 => Order(false),
        2 => Order(true),
        d => {
            let names = [(0, "ELFDATANONE"), (1, "ELFDATA2LSB"), (2, "ELFDATA2MSB")];
            return Err(format_error(
                0,
                "unknown ELF data encoding",
                Some(string_name(d.into(), &names)),
            ));
        }
    };
    let versions = [(0, "EV_NONE"), (1, "EV_CURRENT")];
    if ident[6] != 1 {
        return Err(format_error(
            0,
            "unknown ELF version",
            Some(string_name(ident[6].into(), &versions)),
        ));
    }
    let header = read_at(r, 0, if class64 { 64 } else { 52 })?;
    let kind = order.u16(&header[16..]);
    let machine = order.u16(&header[18..]);
    let version = order.u32(&header[20..]) as u8;
    if version != 1 {
        return Err(format_error(
            0,
            "mismatched ELF version",
            Some(string_name(version.into(), &versions)),
        ));
    }
    let (phoff, phentsize, mut phnum, shoff, shentsize, mut shnum, mut shstrndx): (
        i64,
        u64,
        u64,
        i64,
        u64,
        u64,
        u64,
    ) = if class64 {
        (
            order.u64(&header[32..]) as i64,
            order.u16(&header[54..]).into(),
            order.u16(&header[56..]).into(),
            order.u64(&header[40..]) as i64,
            order.u16(&header[58..]).into(),
            order.u16(&header[60..]).into(),
            order.u16(&header[62..]).into(),
        )
    } else {
        (
            order.u32(&header[28..]).into(),
            order.u16(&header[42..]).into(),
            order.u16(&header[44..]).into(),
            order.u32(&header[32..]).into(),
            order.u16(&header[46..]).into(),
            order.u16(&header[48..]).into(),
            order.u16(&header[50..]).into(),
        )
    };
    if shoff < 0 {
        return Err(format_error(0, "invalid shoff", Some(shoff.to_string())));
    }
    if phoff < 0 {
        return Err(format_error(0, "invalid phoff", Some(phoff.to_string())));
    }
    if shoff == 0 && shnum != 0 {
        return Err(format_error(
            0,
            "invalid ELF shnum for shoff=0",
            Some(shnum.to_string()),
        ));
    }
    if shnum > 0 && shstrndx >= shnum {
        return Err(format_error(
            0,
            "invalid ELF shstrndx",
            Some(shstrndx.to_string()),
        ));
    }
    let (want_ph, want_sh) = if class64 { (56, 64) } else { (32, 40) };
    if phnum > 0 && phentsize < want_ph {
        return Err(format_error(
            0,
            "invalid ELF phentsize",
            Some(phentsize.to_string()),
        ));
    }
    if shoff > 0 && (shnum == 0 || phnum == 0xffff) {
        let n = if class64 { 64 } else { 40 };
        let sh = match r
            .get(shoff as usize..)
            .filter(|_| shoff as u64 <= r.len() as u64)
        {
            Some(rest) if rest.len() >= n => &rest[..n],
            Some(rest) if !rest.is_empty() => return Err(SHORT.into()),
            _ => return Err(EOF.into()),
        };
        let (kind, size, link, info) = if class64 {
            (
                order.u32(&sh[4..]),
                order.u64(&sh[32..]),
                order.u32(&sh[40..]),
                order.u32(&sh[44..]),
            )
        } else {
            (
                order.u32(&sh[4..]),
                u64::from(order.u32(&sh[20..])),
                order.u32(&sh[24..]),
                order.u32(&sh[28..]),
            )
        };
        if kind != 0 {
            return Err(format_error(
                shoff,
                "invalid type of the initial section",
                Some(string_name(kind, SECTION_TYPES)),
            ));
        }
        if shnum == 0 {
            if size < 0xff00 {
                return Err(format_error(
                    shoff,
                    "invalid ELF shnum contained in sh_size",
                    Some(shnum.to_string()),
                ));
            }
            shnum = size;
        }
        if phnum == 0xffff {
            if info < 0xffff {
                return Err(format_error(
                    shoff,
                    "invalid ELF phnum contained in sh_info",
                    Some(info.to_string()),
                ));
            }
            phnum = info.into();
        }
        if shstrndx == 0xffff {
            shstrndx = link.into();
            if shstrndx < 0xff00 || shstrndx >= shnum {
                return Err(format_error(
                    shoff,
                    "invalid ELF shstrndx contained in sh_link",
                    Some(shstrndx.to_string()),
                ));
            }
        }
    }
    let phsize = phnum.checked_mul(phentsize).ok_or(SHORT)?;
    if phsize > i64::MAX as u64 {
        return Err(SHORT.into());
    }
    let phdata = if phsize == 0 {
        &[][..]
    } else {
        read_at(r, phoff as u64, phsize)?
    };
    for i in 0..phnum {
        let p = &phdata[(i * phentsize) as usize..];
        let (off, filesz) = if class64 {
            (order.u64(&p[8..]), order.u64(&p[32..]))
        } else {
            (
                u64::from(order.u32(&p[4..])),
                u64::from(order.u32(&p[16..])),
            )
        };
        let at = phoff.wrapping_add((i * phentsize) as i64);
        if (off as i64) < 0 {
            return Err(format_error(
                at,
                "invalid program header offset",
                Some(off.to_string()),
            ));
        }
        if (filesz as i64) < 0 {
            return Err(format_error(
                at,
                "invalid program header file size",
                Some(filesz.to_string()),
            ));
        }
    }
    if shnum > 0 && shentsize < want_sh {
        return Err(format_error(
            0,
            "invalid ELF shentsize",
            Some(shentsize.to_string()),
        ));
    }
    let shsize = shnum.checked_mul(shentsize).ok_or(SHORT)?;
    if shsize > i64::MAX as u64 {
        return Err(SHORT.into());
    }
    let shdata = if shsize == 0 {
        &[][..]
    } else {
        read_at(r, shoff as u64, shsize)?
    };
    let mut sections = vec![];
    let mut names = vec![];
    for i in 0..shnum {
        let s = &shdata[(i * shentsize) as usize..];
        names.push(order.u32(s));
        let mut sec = if class64 {
            Section {
                name: String::new(),
                kind: order.u32(&s[4..]),
                flags: order.u64(&s[8..]),
                offset: order.u64(&s[24..]),
                file_size: order.u64(&s[32..]),
                size: 0,
                link: order.u32(&s[40..]),
                info: order.u32(&s[44..]),
                compression: 0,
                compression_offset: 0,
            }
        } else {
            Section {
                name: String::new(),
                kind: order.u32(&s[4..]),
                flags: order.u32(&s[8..]).into(),
                offset: order.u32(&s[16..]).into(),
                file_size: order.u32(&s[20..]).into(),
                size: 0,
                link: order.u32(&s[24..]),
                info: order.u32(&s[28..]),
                compression: 0,
                compression_offset: 0,
            }
        };
        let at = shoff.wrapping_add((i * shentsize) as i64);
        if (sec.offset as i64) < 0 {
            return Err(format_error(
                at,
                "invalid section offset",
                Some((sec.offset as i64).to_string()),
            ));
        }
        if (sec.file_size as i64) < 0 {
            return Err(format_error(
                at,
                "invalid section size",
                Some((sec.file_size as i64).to_string()),
            ));
        }
        if sec.flags & SHF_COMPRESSED == 0 {
            sec.size = sec.file_size;
        } else {
            let n = if class64 { 24 } else { 12 };
            let body = window(r, sec.offset, sec.file_size);
            let ch = body.get(..n).ok_or(EOF)?;
            sec.compression = order.u32(ch);
            sec.size = if class64 {
                order.u64(&ch[8..])
            } else {
                order.u32(&ch[4..]).into()
            };
            sec.compression_offset = n as u64;
        }
        sections.push(sec);
    }
    let mut file = File {
        data: r,
        class64,
        order,
        kind,
        machine,
        sections,
    };
    if file.sections.is_empty() || shstrndx == 0 {
        return Ok(file);
    }
    let shstr = file.sections[shstrndx as usize].clone();
    if shstr.kind != 3 {
        return Err(format_error(
            shoff.wrapping_add((shstrndx * shentsize) as i64),
            "invalid ELF section name string table type",
            Some(string_name(shstr.kind, SECTION_TYPES)),
        ));
    }
    let table = file.section_data(shstrndx as usize)?;
    for (i, &n) in names.iter().enumerate() {
        file.sections[i].name = c_string(&table, n as usize).ok_or_else(|| {
            format_error(
                shoff.wrapping_add((i as u64 * shentsize) as i64),
                "bad section name index",
                Some(n.to_string()),
            )
        })?;
    }
    Ok(file)
}

fn c_string(table: &[u8], start: usize) -> Option<String> {
    let rest = table.get(start..).filter(|r| !r.is_empty())?;
    let end = rest.iter().position(|&c| c == 0)?;
    Some(String::from_utf8_lossy(&rest[..end]).into_owned())
}

/// saferio.ReadData's error for a reader that ended after `got` of `want` bytes.
fn short(got: u64) -> String {
    if got == 0 { EOF.into() } else { SHORT.into() }
}

impl File<'_> {
    /// Section.Data: saferio.ReadData over the reader Section.Open returns.
    fn section_data(&mut self, i: usize) -> Result<Vec<u8>, String> {
        enum Reader {
            Nobits,
            Raw,
            Failed(String),
            Zlib,
            Zstd,
        }
        let s = &mut self.sections[i];
        let raw = window(self.data, s.offset, s.file_size);
        let reader = if s.kind == 8 {
            Reader::Nobits
        } else if s.flags & SHF_COMPRESSED == 0 {
            if !s.name.starts_with(".zdebug") || raw.len() < 12 || &raw[..4] != b"ZLIB" {
                Reader::Raw
            } else {
                s.compression_offset = 12;
                s.compression = 1;
                s.size = u64::from_be_bytes(raw[4..12].try_into().unwrap());
                Reader::Zlib
            }
        } else if s.flags & SHF_ALLOC != 0 {
            Reader::Failed(format_error(
                s.offset as i64,
                "SHF_COMPRESSED applies only to non-allocable sections",
                Some(string_name(s.compression, COMPRESSION)),
            ))
        } else {
            match s.compression {
                1 => Reader::Zlib,
                2 => Reader::Zstd,
                c => Reader::Failed(format_error(
                    s.offset as i64,
                    "unknown compression type",
                    Some(string_name(c, COMPRESSION)),
                )),
            }
        };
        let size = s.size;
        if (size as i64) < 0 {
            return Err(SHORT.into());
        }
        if size == 0 {
            return Ok(vec![]);
        }
        let stream = s
            .file_size
            .checked_sub(s.compression_offset)
            .map_or(&[][..], |n| window(raw, s.compression_offset, n));
        let (out, error) = match reader {
            Reader::Nobits => return Err("unexpected read from SHT_NOBITS section".into()),
            Reader::Raw => return read(raw, size),
            Reader::Failed(e) => return Err(e),
            Reader::Zlib => {
                let mut out = vec![];
                let read = flate2::read::ZlibDecoder::new(stream)
                    .take(size)
                    .read_to_end(&mut out);
                (out, read.err().map(|e| e.to_string()))
            }
            Reader::Zstd => zstd(stream, size),
        };
        if out.len() as u64 >= size {
            return Ok(out[..size as usize].to_vec());
        }
        Err(error.unwrap_or_else(|| short(out.len() as u64)))
    }

    fn symbols(&mut self) -> Result<Vec<(u16, u64)>, String> {
        let Some(i) = self.sections.iter().position(|s| s.kind == 2) else {
            return Err("no symbol section".into());
        };
        let data = self
            .section_data(i)
            .map_err(|e| format!("cannot load symbol section: {e}"))?;
        if data.is_empty() {
            return Err("no symbol section".into());
        }
        let size = if self.class64 { 24 } else { 16 };
        if data.len() % size != 0 {
            return Err(if self.class64 {
                "length of symbol section is not a multiple of Sym64Size"
            } else {
                "length of symbol section is not a multiple of SymSize"
            }
            .into());
        }
        let link = self.sections[i].link as usize;
        if link == 0 || link >= self.sections.len() {
            return Err(
                "cannot load string table section: section has invalid string table link".into(),
            );
        }
        self.section_data(link)
            .map_err(|e| format!("cannot load string table section: {e}"))?;
        let o = self.order;
        Ok(data[size..]
            .chunks(size)
            .map(|s| {
                if self.class64 {
                    (o.u16(&s[6..]), o.u64(&s[8..]))
                } else {
                    (o.u16(&s[14..]), o.u32(&s[4..]).into())
                }
            })
            .collect())
    }

    fn relocate(&mut self, dst: &mut [u8], rels: &[u8]) -> Result<(), String> {
        let (rela, wide) = match (self.class64, self.machine) {
            (true, 62 | 183 | 21 | 8 | 258 | 243 | 22 | 43) => (true, true),
            (false, 3 | 40 | 8) => (false, false),
            (false, 20) => (true, false),
            _ => return Err("applyRelocations: not implemented".into()),
        };
        let entry = match (rela, wide) {
            (true, true) => 24,
            (true, false) => 12,
            _ => 8,
        };
        if !rels.len().is_multiple_of(entry) {
            return Err(format!(
                "length of relocation section is not a multiple of {entry}"
            ));
        }
        let symbols = self.symbols()?;
        let o = self.order;
        for r in rels.chunks(entry) {
            let (off, info, addend) = if wide {
                (o.u64(r), o.u64(&r[8..]), o.u64(&r[16..]) as i64)
            } else {
                let addend = if rela {
                    i64::from(o.u32(&r[8..]) as i32)
                } else {
                    0
                };
                (u64::from(o.u32(r)), u64::from(o.u32(&r[4..])), addend)
            };
            let (sym, kind) = match (self.machine, wide) {
                (8, true) if o.0 => (info >> 32, info & 0xff),
                (8, true) => (info & 0xffff_ffff, info >> 56),
                (43, _) => (info >> 32, info & 0xff),
                (_, true) => (info >> 32, info & 0xffff),
                _ => (info >> 8, info & 0xff),
            };
            if sym == 0 || sym > symbols.len() as u64 {
                continue;
            }
            let (section, value) = symbols[sym as usize - 1];
            let checked = !matches!(self.machine, 3 | 40) && !(self.machine == 8 && !wide);
            if checked && (section == 0 || section >= 0xff00) {
                continue;
            }
            let width = match (self.machine, kind) {
                (62, 1) | (183, 257) | (21, 38) | (8, 18) if wide => 8,
                (258, 2) | (243, 2) | (22, 22) | (43, 32 | 54) => 8,
                (62, 10)
                | (183, 258)
                | (21, 1)
                | (258, 1)
                | (243, 1)
                | (22, 4)
                | (43, 3 | 23)
                | (20, 1) => 4,
                (8, 2) if wide => 4,
                (3, 1) | (40, 2) | (8, 2) => {
                    put(o, dst, off, 4, value, 0, true);
                    continue;
                }
                _ => continue,
            };
            put(o, dst, off, width, value, addend, false);
        }
        Ok(())
    }

    fn dwarf_data(&mut self, i: usize) -> Result<Vec<u8>, String> {
        let mut b = self.section_data(i)?;
        if self.kind == 2 {
            return Ok(b);
        }
        for r in 0..self.sections.len() {
            let s = &self.sections[r];
            if !matches!(s.kind, 4 | 9) || s.info as usize != i {
                continue;
            }
            let rels = self.section_data(r)?;
            self.relocate(&mut b, &rels)?;
        }
        Ok(b)
    }

    fn dwarf(&mut self) -> Result<(), String> {
        let suffix = |s: &Section| -> Option<String> {
            s.name
                .strip_prefix(".debug_")
                .or_else(|| s.name.strip_prefix(".zdebug_"))
                .map(str::to_string)
        };
        let base = ["abbrev", "info", "str", "line", "ranges"];
        let (mut abbrev, mut info) = (vec![], vec![]);
        for i in 0..self.sections.len() {
            let Some(name) = suffix(&self.sections[i]).filter(|n| base.contains(&n.as_str()))
            else {
                continue;
            };
            let data = self.dwarf_data(i)?;
            match name.as_str() {
                "abbrev" => abbrev = data,
                "info" => info = data,
                _ => {}
            }
        }
        let mut d = super::dwarf_check::Dwarf::new(&abbrev, &info)?;
        for i in 0..self.sections.len() {
            let Some(name) = suffix(&self.sections[i]).filter(|n| !base.contains(&n.as_str()))
            else {
                continue;
            };
            let data = self.dwarf_data(i)?;
            if name == "types" {
                d.types(&format!("types-{i}"), &data)?;
            }
        }
        Ok(())
    }

    fn build_id(&mut self) -> String {
        let Some(i) = self
            .sections
            .iter()
            .position(|s| s.name == ".note.gnu.build-id")
        else {
            return String::new();
        };
        let Ok(data) = self.section_data(i) else {
            return String::new();
        };
        if data.len() < 12 {
            return String::new();
        }
        let name = self.order.u32(&data);
        let desc = self.order.u32(&data[4..]);
        let off = 12u32.wrapping_add(name.wrapping_add(3) & !3);
        let end = off.wrapping_add(desc);
        if end as i32 as i64 > data.len() as i64 || off > end {
            return String::new();
        }
        hex::encode(&data[off as usize..end as usize])
    }
}

fn read(raw: &[u8], size: u64) -> Result<Vec<u8>, String> {
    if (raw.len() as u64) < size {
        return Err(short(raw.len() as u64));
    }
    Ok(raw[..size as usize].to_vec())
}

fn put(o: Order, slice: &mut [u8], start: u64, length: u64, sym: u64, addend: i64, read: bool) {
    let Some(end) = start
        .checked_add(length)
        .filter(|&e| e <= slice.len() as u64)
    else {
        return;
    };
    if addend < 0 {
        return;
    }
    let s = &mut slice[start as usize..end as usize];
    if length == 4 {
        let ae = (addend as u32).wrapping_add(if read { o.u32(s) } else { 0 });
        o.put32(s, (sym as u32).wrapping_add(ae));
    } else {
        let ae = (addend as u64).wrapping_add(if read { o.u64(s) } else { 0 });
        o.put64(s, sym.wrapping_add(ae));
    }
}

/// internal/zstd's Reader over a section: frame and block headers as Go checks them, blocks
/// decoded by ruzstd.
fn zstd(stream: &[u8], size: u64) -> (Vec<u8>, Option<String>) {
    use ruzstd::decoding::{BlockDecodingStrategy, FrameDecoder};
    let mut out = vec![];
    let mut pos = 0usize;
    let mut offset = 0i64;
    let mut read_one = false;
    let fail = |out: Vec<u8>, at: i64, msg: &str| {
        (
            out,
            Some(format!("zstd decompression error at {at}: {msg}")),
        )
    };
    let le = |b: &[u8]| u32::from_le_bytes(b[..4].try_into().unwrap());
    loop {
        if out.len() as u64 >= size {
            return (out, None);
        }
        let frame = pos;
        let Some(magic) = stream.get(pos..pos + 4) else {
            if pos == stream.len() && read_one {
                return (out, None);
            }
            return fail(out, offset, SHORT);
        };
        let magic = le(magic);
        if magic != 0xfd2f_b528 {
            if !(0x184d_2a50..=0x184d_2a5f).contains(&magic) {
                return fail(out, offset, "invalid magic number");
            }
            offset += 4;
            pos += 4;
            let Some(n) = stream.get(pos..pos + 4) else {
                return fail(out, offset, SHORT);
            };
            let n = le(n) as usize;
            pos += 4;
            offset += 4;
            if n > 0 {
                if pos as i64 > stream.len() as i64 - n as i64 {
                    offset += (stream.len() - pos) as i64;
                    return fail(out, offset, SHORT);
                }
                pos += n;
                offset += n as i64;
            }
            read_one = true;
            continue;
        }
        let Some(&descriptor) = stream.get(pos + 4) else {
            return fail(out, offset + 4, SHORT);
        };
        let single = descriptor & 0x20 != 0;
        let mut fcs = 1usize << (descriptor >> 6);
        if fcs == 1 && !single {
            fcs = 0;
        }
        let window_size = if single { 0 } else { 1 };
        if descriptor & 8 != 0 {
            return fail(
                out,
                offset + 4,
                "reserved bit set in frame header descriptor",
            );
        }
        let checksum = descriptor & 4 != 0;
        let dict = match descriptor & 3 {
            0 => 0,
            f => 1 << (f - 1),
        };
        let header = window_size + dict + fcs;
        let Some(fields) = stream.get(pos + 5..pos + 5 + header) else {
            return fail(out, offset + 5, SHORT);
        };
        let mut window = 0u64;
        if !single {
            let d = fields[0];
            let base = 1u64 << ((d >> 3) + 10);
            window = base + base / 8 * u64::from(d & 7);
        }
        if fields[window_size..window_size + dict]
            .iter()
            .any(|&b| b != 0)
        {
            return fail(out, offset + 5, "dictionaries are not supported");
        }
        let f = &fields[window_size + dict..];
        let (known, mut remaining) = match fcs {
            0 => (false, 0),
            1 => (true, u64::from(f[0])),
            2 => (true, 256 + u64::from(u16::from_le_bytes([f[0], f[1]]))),
            4 => (true, u64::from(le(f))),
            _ => (true, u64::from_le_bytes(f[..8].try_into().unwrap())),
        };
        if single {
            window = remaining;
        }
        let window = window.min(8 << 20);
        pos += 5 + header;
        offset += (5 + header) as i64;
        read_one = true;
        let mut decoder = FrameDecoder::new();
        let mut source = &stream[frame..];
        let ruzstd = decoder.reset(&mut source).map(|_| ());
        let mut source = &stream[pos..];
        loop {
            if out.len() as u64 >= size {
                return (out, None);
            }
            let Some(h) = stream.get(pos..pos + 3) else {
                return fail(out, offset, SHORT);
            };
            let h = u32::from(h[0]) | u32::from(h[1]) << 8 | u32::from(h[2]) << 16;
            let (last, kind, block) = (h & 1 != 0, (h >> 1) & 3, (h >> 3) as usize);
            if block > 128 << 10 || window > 0 && block as u64 > window {
                return fail(out, offset + 3, "block size too large");
            }
            let read = match kind {
                0 => block,
                1 => 1,
                2 => block,
                _ => return fail(out, offset + 3, "invalid block type"),
            };
            if stream.len() - (pos + 3) < read {
                return fail(out, offset + 3, SHORT);
            }
            let produced = if let Err(e) = &ruzstd {
                return fail(out, offset + 3, &e.to_string());
            } else {
                if let Err(e) =
                    decoder.decode_blocks(&mut source, BlockDecodingStrategy::UptoBlocks(1))
                {
                    return fail(out, offset + 3, &e.to_string());
                }
                decoder.collect().unwrap_or_default()
            };
            let relative = (3 + read) as i64;
            offset += if kind == 2 { 3 } else { relative };
            if kind == 2 {
                offset += block as i64;
            }
            pos += 3 + read;
            let check_at = offset + if kind == 2 { 3 } else { relative };
            if known {
                if produced.len() as u64 > remaining {
                    return fail(out, check_at, "too many uncompressed bytes in frame");
                }
                remaining -= produced.len() as u64;
            }
            out.extend(produced);
            if last {
                if known && remaining != 0 {
                    return fail(out, check_at, "not enough uncompressed bytes for frame");
                }
                if checksum {
                    let Some(sum) = stream.get(pos..pos + 4) else {
                        return fail(out, offset, SHORT);
                    };
                    let want = le(sum);
                    let got = decoder.get_calculated_checksum().unwrap_or(want);
                    if got != want {
                        return fail(
                            out,
                            offset,
                            &format!("invalid checksum: got {got:#x} want {want:#x}"),
                        );
                    }
                    pos += 4;
                    offset += 4;
                }
                break;
            }
        }
    }
}

/// dart.ReadBuildID: the build ID, or why Go refuses the file.
pub fn read_build_id(data: &[u8]) -> Result<String, String> {
    let mut f = new_file(data).map_err(|e| format!("not an ELF file: {e}"))?;
    f.dwarf().map_err(|e| format!("reading DWARF: {e}"))?;
    f.symbols().map_err(|e| format!("reading symbols: {e}"))?;
    Ok(f.build_id())
}
