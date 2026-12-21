use super::*;
use addr2line::{
    Context,
    gimli::{Dwarf, EndianSlice, RunTimeEndian, SectionId},
};
use object::{
    Object, ObjectSection, ObjectSegment, ObjectSymbol,
    read::macho::{FatArch, MachOFatFile32},
};

#[derive(Default)]
pub struct Upload {
    pub arch: String,
    pub debug_id: String,
}

fn normalize(id: &str) -> String {
    id.chars()
        .filter(char::is_ascii_hexdigit)
        .map(|c| c.to_ascii_lowercase())
        .collect()
}
fn architecture(input: &str) -> Option<String> {
    let s = input.trim().to_ascii_lowercase();
    if s.is_empty() || !s.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_') {
        return None;
    }
    Some(match s.as_str() {
        "x86_64" | "amd64" => "x64".into(),
        "aarch64" => "arm64".into(),
        "armv7" => "arm".into(),
        "x86" | "i386" => "ia32".into(),
        _ => s,
    })
}
fn key(project: &str, id: &str, arch: Option<&str>) -> PathBuf {
    let root = PathBuf::new();
    match arch {
        Some(arch) => root
            .join("dartsymbols")
            .join(project)
            .join(format!("{id}-{arch}.symbols")),
        None => root
            .join("iossymbols")
            .join(project)
            .join(format!("{id}.dsym")),
    }
}
fn store(path: &Path, data: &[u8]) -> Result<()> {
    write(path, data)?;
    // The Go reader prefers its compiled index over the uploaded object after a restart.
    storage::delete(path.with_extension("tw")).map_err(internal)
}
fn slices(data: &[u8]) -> object::Result<Vec<&[u8]>> {
    if data.starts_with(&[0xca, 0xfe, 0xba, 0xbe]) {
        MachOFatFile32::parse(data)?
            .arches()
            .iter()
            .map(|a| a.data(data))
            .collect()
    } else {
        Ok(vec![data])
    }
}
fn uuid(slice: &[u8]) -> Option<String> {
    object::File::parse(slice)
        .ok()?
        .mach_uuid()
        .ok()?
        .map(hex::encode)
}
pub fn macho(data: &[u8]) -> bool {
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
pub fn ios(project: &str, file: &str, data: &[u8]) -> Result<()> {
    let ids = super::macho::uuids(data)
        .map_err(|e| validation(&format!("{file} is not a valid dSYM: {e}")))?;
    for id in ids.into_iter().collect::<std::collections::BTreeSet<_>>() {
        store(&key(project, &id, None), data)?
    }
    Ok(())
}
/// What dart.ReadBuildID says about a file it cannot read: debug/elf's and debug/dwarf's words
/// for the mistakes an upload makes.
fn elf_problem(data: &[u8]) -> Option<String> {
    let name = |n: u8, names: &[&str]| match names.get(n as usize) {
        Some(s) => s.to_string(),
        None => format!(
            "{}+{}",
            names[names.len() - 1],
            n as usize + 1 - names.len()
        ),
    };
    let ident = |msg: &str, v: String| {
        Some(format!(
            "not an ELF file: {msg} '{v}' in record at byte 0x0"
        ))
    };
    if data.len() < 16 {
        return ident("cannot read ELF identifier", "EOF".into());
    }
    if !data.starts_with(b"\x7fELF") {
        return ident(
            "bad magic number",
            format!("[{} {} {} {}]", data[0], data[1], data[2], data[3]),
        );
    }
    if !matches!(data[4], 1 | 2) {
        return ident(
            "unknown ELF class",
            name(data[4], &["ELFCLASSNONE", "ELFCLASS32", "ELFCLASS64"]),
        );
    }
    if !matches!(data[5], 1 | 2) {
        return ident(
            "unknown ELF data encoding",
            name(data[5], &["ELFDATANONE", "ELFDATA2LSB", "ELFDATA2MSB"]),
        );
    }
    if data[6] != 1 {
        return ident(
            "unknown ELF version",
            name(data[6], &["EV_NONE", "EV_CURRENT"]),
        );
    }
    let Ok(obj) = object::File::parse(data) else {
        return Some("not an ELF file: EOF".into());
    };
    let info = [".debug_info", ".zdebug_info"]
        .iter()
        .find_map(|n| obj.section_by_name(n))
        .and_then(|s| s.uncompressed_data().ok())
        .map_or(0, |d| d.len());
    if info < 6 {
        return Some(format!(
            "reading DWARF: decoding dwarf section info at offset {info:#x}: too short"
        ));
    }
    if obj.symbol_table().is_none() {
        return Some("reading symbols: no symbol section".into());
    }
    None
}
impl Upload {
    pub fn dart(&self, project: &str, file: &str, data: &[u8]) -> Result<()> {
        let token = if self.arch.is_empty() {
            file.trim_end_matches(".symbols")
                .rsplit_once('-')
                .map_or("", |(_, s)| s)
        } else {
            &self.arch
        };
        if token.is_empty() {
            return Err(err(
                400,
                &format!("cannot determine arch for {file}; pass an 'arch' field"),
            ));
        }
        let arch=architecture(token).ok_or_else(||err(400,&format!("invalid arch {token:?} for {file}; expected an architecture token like arm64, x64, arm, or ia32")))?;
        let bad = |e: &str| validation(&format!("{file} is not a valid Dart symbols file: {e}"));
        if let Some(problem) = elf_problem(data) {
            return Err(bad(&problem));
        }
        let obj = object::File::parse(data).map_err(|_| bad("not an ELF file: EOF"))?;
        let mut id = normalize(&self.debug_id);
        if let Some(note) = obj.build_id().ok().flatten().map(hex::encode) {
            if !id.is_empty() && id != note {
                return Err(validation(&format!(
                    "debug_id {id} does not match the build-id note {note} in {file}"
                )));
            }
            id = note;
        }
        if id.is_empty() {
            return Err(err(
                400,
                &format!(
                    "no debug_id for {file}; the file has no build-id note, so pass a 'debug_id' field (the Mach-O UUID)"
                ),
            ));
        }
        store(&key(project, &id, Some(&arch)), data)
    }
}

fn filename(file: &str, ios: bool) -> &str {
    if ios {
        return file.rsplit('/').next().unwrap_or(file);
    }
    if file.starts_with('/')
        && let Some(i) = file.rfind("/lib/")
    {
        return &file[file[..i].rfind('/').unwrap_or(i)..];
    }
    file
}
struct Frame {
    id: String,
    offset: u64,
    image: String,
    lines: Vec<String>,
}
fn lookup(data: &[u8], id: &str, ios: bool, frames: &mut [Frame]) -> Option<()> {
    let bytes = if ios {
        slices(data)
            .ok()?
            .into_iter()
            .find(|slice| uuid(slice).as_deref() == Some(id))?
    } else {
        data
    };
    let obj = object::File::parse(bytes).ok()?;
    let endian = if obj.is_little_endian() {
        RunTimeEndian::Little
    } else {
        RunTimeEndian::Big
    };
    let sections = Dwarf::load(|section: SectionId| -> object::Result<_> {
        let bytes = match obj.section_by_name(section.name()) {
            Some(s) => s.data()?,
            None => &[],
        };
        Ok(EndianSlice::new(bytes, endian))
    })
    .ok()?;
    let ctx = Context::from_dwarf(sections).ok()?;
    let image_base = obj
        .segments()
        .find(|s| s.name().ok().flatten() == Some("__TEXT"))
        .map(|s| s.address());
    for f in frames.iter_mut().filter(|f| f.id == id) {
        let base = if ios {
            image_base
        } else {
            obj.symbol_by_name(&f.image).map(|s| s.address())
        };
        let Some(pc) = base.and_then(|base| base.checked_add(f.offset)) else {
            continue;
        };
        let Ok(mut matches) = ctx.find_frames(pc).skip_all_loads() else {
            continue;
        };
        while let Ok(Some(row)) = matches.next() {
            let Some(name) = row.function.as_ref().and_then(|f| f.raw_name().ok()) else {
                continue;
            };
            let Some(loc) = row.location else { continue };
            let Some(file) = loc.file else { continue };
            let mut location = filename(file, ios).to_owned();
            if let Some(line) = loc.line.filter(|n| *n > 0) {
                location.push_str(&format!(":{line}"));
                if let Some(col) = loc.column.filter(|n| *n > 0) {
                    location.push_str(&format!(":{col}"))
                }
            }
            f.lines.push(format!("{name} ({location})"));
            if f.lines.len() == 50 {
                break;
            }
        }
    }
    Some(())
}
pub fn resolve(project: &str, raw: &str, language: &str) -> String {
    static IOS: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"^\s*#[0-9]+\s+([0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12})\s+0x([0-9a-fA-F]+)\s*(.*)$").unwrap()
    });
    static DART: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"^\s*#[0-9]+\s+abs\s+[0-9a-fA-F]+(?:\s+virt\s+[0-9a-fA-F]+)?\s+(_kDart(?:Isolate|Vm)SnapshotInstructions)\+0x([0-9a-fA-F]+)").unwrap()
    });
    static BUILD: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"build_id:\s*'([0-9a-fA-F]+)'").unwrap());
    static ARCH: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"os:\s*\S+\s+arch:\s*(\S+)").unwrap());
    let ios = matches!(language, "ios" | "swift");
    let arch = if ios {
        None
    } else {
        ARCH.captures(raw).and_then(|c| architecture(&c[1]))
    };
    let build = BUILD
        .captures(raw)
        .map(|c| normalize(&c[1]))
        .unwrap_or_default();
    let pattern = if ios { &IOS } else { &DART };
    let mut frames: Vec<_> = raw
        .lines()
        .filter_map(|line| {
            let c = pattern.captures(line)?;
            let offset = u64::from_str_radix(&c[2], 16).ok()?;
            let (id, image) = if ios {
                let id = normalize(&c[1]);
                let image = c[3].trim();
                let label = if image.is_empty() { &id[..8] } else { image };
                (id.clone(), label.to_owned())
            } else {
                (build.clone(), c[1].to_owned())
            };
            Some(Frame {
                id,
                offset,
                image,
                lines: vec![],
            })
        })
        .take(50)
        .collect();
    if frames.is_empty() {
        return raw.to_owned();
    }
    let ids: std::collections::BTreeSet<_> = frames.iter().map(|f| f.id.clone()).collect();
    for id in ids {
        if !id.is_empty()
            && (ios || arch.is_some())
            && let Ok(data) = storage::read(key(project, &id, arch.as_deref()))
        {
            lookup(&data, &id, ios, &mut frames);
        }
    }
    let mut result = raw
        .split('\n')
        .take_while(|line| !line.trim_start().starts_with("***"))
        .collect::<Vec<_>>()
        .join("\n");
    result.truncate(result.trim_end_matches('\n').len());
    let prefix = if ios { "0x" } else { "" };
    for (n, line) in frames
        .into_iter()
        .flat_map(|mut f| {
            if f.lines.is_empty() {
                f.lines.push(format!("{}+{prefix}{:x}", f.image, f.offset))
            }
            f.lines
        })
        .take(50)
        .enumerate()
    {
        if !result.is_empty() {
            result.push('\n')
        }
        result.push_str(&format!("#{n}  {line}"));
    }
    result
}
