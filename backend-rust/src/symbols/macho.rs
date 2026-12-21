//! The LC_UUIDs of a Mach-O file or fat archive, read the way debug/macho's NewFile and
//! NewFatFile read it, so a file Go refuses is refused with Go's words.

const EOF: &str = "EOF";
const SHORT: &str = "unexpected EOF";

/// An io.ReaderAt over `data[base..]`, cut at `size` like an io.SectionReader.
#[derive(Clone, Copy)]
struct View<'a> {
    data: &'a [u8],
    base: u64,
    size: u64,
}
impl<'a> View<'a> {
    fn at(&self, off: u64, n: u64) -> Result<&'a [u8], &'static str> {
        if n == 0 {
            return Ok(&[]);
        }
        if off >= self.size || n > self.size - off {
            return Err(EOF);
        }
        let start = self.base.checked_add(off).ok_or(EOF)?;
        let end = start.checked_add(n).ok_or(EOF)?;
        if end > self.data.len() as u64 {
            return Err(EOF);
        }
        Ok(&self.data[start as usize..end as usize])
    }
    /// binary.Read through a reader positioned at `off`: EOF for nothing, else a short read.
    fn read(&self, off: u64, n: u64) -> Result<&'a [u8], &'static str> {
        self.at(off, n).map_err(|_| {
            let available = self
                .size
                .saturating_sub(off)
                .min((self.data.len() as u64).saturating_sub(self.base.saturating_add(off)));
            if available == 0 { EOF } else { SHORT }
        })
    }
}
fn read(b: &[u8], n: usize) -> Result<&[u8], String> {
    match b.get(..n) {
        Some(b) => Ok(b),
        None if b.is_empty() => Err(EOF.into()),
        None => Err(SHORT.into()),
    }
}
fn format(msg: &str, val: Option<String>, off: u64) -> String {
    match val {
        Some(v) => format!("{msg} '{v}' in record at byte {off:#x}"),
        None => format!("{msg} in record at byte {off:#x}"),
    }
}
struct File {
    uuid: Option<String>,
    kind: u32,
}
fn new_file(r: View) -> Result<File, String> {
    let ident = r.at(0, 4)?;
    let be = u32::from_be_bytes(ident.try_into().unwrap());
    let le = u32::from_le_bytes(ident.try_into().unwrap());
    let (big, magic) = if be & !1 == 0xfeedface {
        (true, be)
    } else if le & !1 == 0xfeedface {
        (false, le)
    } else {
        return Err(format("invalid magic number", None, 0));
    };
    let u32_at = |b: &[u8], i: usize| {
        let w: [u8; 4] = b[i..i + 4].try_into().unwrap();
        if big {
            u32::from_be_bytes(w)
        } else {
            u32::from_le_bytes(w)
        }
    };
    let u64_at = |b: &[u8], i: usize| {
        let w: [u8; 8] = b[i..i + 8].try_into().unwrap();
        if big {
            u64::from_be_bytes(w)
        } else {
            u64::from_le_bytes(w)
        }
    };
    let header = r.read(0, 28)?;
    let (kind, ncmd, cmdsz) = (u32_at(header, 12), u32_at(header, 16), u32_at(header, 20));
    let wide = magic == 0xfeedfacf;
    let mut offset: u64 = if wide { 32 } else { 28 };
    let mut dat = r.at(offset, cmdsz as u64)?;
    let mut uuid = None;
    let mut symbols: Option<u64> = None;
    for _ in 0..ncmd {
        if dat.len() < 8 {
            return Err(format("command block too small", None, offset));
        }
        let (cmd, siz) = (u32_at(dat, 0), u32_at(dat, 4));
        if siz < 8 || siz as usize > dat.len() {
            return Err(format("invalid command block size", None, offset));
        }
        let (cmddat, rest) = dat.split_at(siz as usize);
        dat = rest;
        offset += siz as u64;
        let mut segment = None;
        match cmd {
            0x8000001c | 0xc => {
                let hdr = read(cmddat, if cmd == 0xc { 24 } else { 12 })?;
                let at = u32_at(hdr, 8);
                if at as usize >= cmddat.len() {
                    let what = if cmd == 0xc {
                        "invalid name in dynamic library command"
                    } else {
                        "invalid path in rpath command"
                    };
                    return Err(format(what, Some(at.to_string()), offset));
                }
            }
            0x2 => {
                let hdr = read(cmddat, 24)?;
                let (symoff, nsyms, stroff, strsize) = (
                    u32_at(hdr, 8),
                    u32_at(hdr, 12),
                    u32_at(hdr, 16),
                    u32_at(hdr, 20),
                );
                let strtab = r.at(stroff as u64, strsize as u64)?;
                let size = if wide { 16 } else { 12 };
                let symdat = r.at(symoff as u64, nsyms as u64 * size)?;
                for sym in symdat.chunks(size as usize) {
                    let name = u32_at(sym, 0);
                    if name as usize >= strtab.len() {
                        return Err(format(
                            "invalid name in symbol table",
                            Some(name.to_string()),
                            offset,
                        ));
                    }
                }
                symbols = Some(nsyms as u64);
            }
            0xb => {
                let hdr = read(cmddat, 80)?;
                let Some(count) = symbols else {
                    return Err(format(
                        "dynamic symbol table seen before any ordinary symbol table",
                        None,
                        offset,
                    ));
                };
                let (first, n) = (u32_at(hdr, 24), u32_at(hdr, 28));
                if first as u64 > count {
                    return Err(format(
                        &format!(
                            "undefined symbols index in dynamic symbol table command is greater than symbol table length ({first} > {count})"
                        ),
                        None,
                        offset,
                    ));
                }
                let end = first.wrapping_add(n);
                if end as u64 > count {
                    return Err(format(
                        &format!(
                            "number of undefined symbols after index in dynamic symbol table command is greater than symbol table length ({end} > {count})"
                        ),
                        None,
                        offset,
                    ));
                }
                r.at(u32_at(hdr, 56) as u64, u32_at(hdr, 60) as u64 * 4)?;
            }
            0x1 | 0x19 => {
                let (head, section) = if cmd == 0x19 { (72, 80) } else { (56, 68) };
                let hdr = read(cmddat, head)?;
                let (fileoff, filesz, nsect) = if cmd == 0x19 {
                    (u64_at(hdr, 40), u64_at(hdr, 48), u32_at(hdr, 64))
                } else {
                    (
                        u32_at(hdr, 32) as u64,
                        u32_at(hdr, 36) as u64,
                        u32_at(hdr, 48),
                    )
                };
                let mut b = &cmddat[head..];
                for _ in 0..nsect {
                    let sh = read(b, section)?;
                    b = &b[section..];
                    let (reloff, nreloc) = if cmd == 0x19 {
                        (u32_at(sh, 56), u32_at(sh, 60))
                    } else {
                        (u32_at(sh, 48), u32_at(sh, 52))
                    };
                    if nreloc > 0 {
                        r.at(reloff as u64, nreloc as u64 * 8)?;
                    }
                }
                segment = Some((fileoff, filesz));
            }
            _ => {
                if uuid.is_none() && cmd == 0x1b && cmddat.len() >= 24 {
                    uuid = Some(hex::encode(&cmddat[8..24]))
                }
            }
        }
        if let Some((fileoff, filesz)) = segment {
            if (fileoff as i64) < 0 {
                return Err(format(
                    "invalid section offset",
                    Some(fileoff.to_string()),
                    offset,
                ));
            }
            if (filesz as i64) < 0 {
                return Err(format(
                    "invalid section file size",
                    Some(filesz.to_string()),
                    offset,
                ));
            }
        }
    }
    Ok(File { uuid, kind })
}
fn cpu_name(cpu: u32) -> String {
    match cpu {
        7 => "Cpu386".into(),
        0x01000007 => "CpuAmd64".into(),
        12 => "CpuArm".into(),
        0x0100000c => "CpuArm64".into(),
        18 => "CpuPpc".into(),
        0x01000012 => "CpuPpc64".into(),
        n => n.to_string(),
    }
}
/// fmt's %#x of a macho.Type, which formats its String().
fn type_hex(kind: u32) -> String {
    let name = match kind {
        1 => "Obj".into(),
        2 => "Exec".into(),
        6 => "Dylib".into(),
        8 => "Bundle".into(),
        n => n.to_string(),
    };
    format!("0x{}", hex::encode(name))
}
fn fat(data: &[u8]) -> Result<Vec<File>, String> {
    let whole = View {
        data,
        base: 0,
        size: u64::MAX,
    };
    let magic = u32::from_be_bytes(data[..4].try_into().unwrap());
    if magic != 0xcafebabe {
        let swapped = magic.swap_bytes();
        let what = if swapped == 0xfeedface || swapped == 0xfeedfacf {
            "not a fat Mach-O file"
        } else {
            "invalid magic number"
        };
        return Err(format(what, None, 0));
    }
    let narch = whole
        .at(4, 4)
        .map_err(|_| format("invalid fat_header", None, 4))?;
    let narch = u32::from_be_bytes(narch.try_into().unwrap());
    let mut offset: u64 = 8;
    if narch < 1 {
        return Err(format("file contains no images", None, offset));
    }
    let mut seen = std::collections::HashSet::new();
    let mut files = vec![];
    let mut first_kind = 0;
    for i in 0..narch {
        let h = whole
            .at(offset, 20)
            .map_err(|_| format("invalid fat_arch header", None, offset))?;
        offset += 20;
        let word = |at: usize| u32::from_be_bytes(h[at..at + 4].try_into().unwrap());
        let (cpu, sub, off, size) = (word(0), word(4), word(8), word(12));
        let file = new_file(View {
            data,
            base: off as u64,
            size: size as u64,
        })?;
        if !seen.insert((cpu as u64) << 32 | sub as u64) {
            return Err(format(
                &format!(
                    "duplicate architecture cpu={}, subcpu={sub:#x}",
                    cpu_name(cpu)
                ),
                None,
                offset,
            ));
        }
        if i == 0 {
            first_kind = file.kind
        } else if file.kind != first_kind {
            return Err(format(
                &format!(
                    "Mach-O type for architecture #{i} (type={}) does not match first (type={})",
                    type_hex(file.kind),
                    type_hex(first_kind)
                ),
                None,
                offset,
            ));
        }
        files.push(file);
    }
    Ok(files)
}
/// ios.ReadUUIDs: the UUID of every slice that has one.
pub fn uuids(data: &[u8]) -> Result<Vec<String>, String> {
    let files = if data.len() >= 4
        && (data[..4] == [0xca, 0xfe, 0xba, 0xbe] || data[..4] == [0xbe, 0xba, 0xfe, 0xca])
    {
        fat(data).map_err(|e| format!("reading fat Mach-O: {e}"))?
    } else {
        vec![
            new_file(View {
                data,
                base: 0,
                size: u64::MAX,
            })
            .map_err(|e| format!("not a Mach-O file: {e}"))?,
        ]
    };
    let out: Vec<String> = files.into_iter().filter_map(|f| f.uuid).collect();
    if out.is_empty() {
        return Err("no Mach-O slice with an LC_UUID".into());
    }
    Ok(out)
}
