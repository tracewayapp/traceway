use super::*;
use addr2line::gimli::{DwarfSections, EndianSlice, RunTimeEndian, SectionId};
use cache::{Artifact, Fail};
use object::{
    Object, ObjectSection, ObjectSegment, ObjectSymbol,
    read::macho::{FatArch, MachOFatFile32},
};
use std::borrow::Cow;

#[derive(Default)]
pub struct Upload {
    pub arch: String,
    pub debug_id: String,
    pub build: String,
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
/// The arch of a trace, which nothing checked before it got here.
fn trace_architecture(input: &str) -> String {
    let known: String = input
        .to_ascii_lowercase()
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_')
        .collect();
    architecture(input).unwrap_or(known)
}
fn ios_key(project: &str, id: &str) -> String {
    format!("iossymbols/{project}/{id}.dsym")
}
fn dart_key(project: &str, id: &str, arch: &str) -> String {
    format!("dartsymbols/{project}/{id}-{arch}.symbols")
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
        write(&ios_key(project, &id), data)?
    }
    Ok(())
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
        let note = super::elf::read_build_id(data)
            .map_err(|e| validation(&format!("{file} is not a valid Dart symbols file: {e}")))?;
        let mut id = normalize(&self.debug_id);
        let note = normalize(&note);
        if !note.is_empty() {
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
        write(&dart_key(project, &id, &arch), data)
    }
}

const IOS: [u8; 8] = *b"TWIO\x01\0\0\0";
const DART: [u8; 8] = *b"TWDF\x03\0\0\0";
const ISOLATE: &str = "_kDartIsolateSnapshotInstructions";
const VM: &str = "_kDartVmSnapshotInstructions";

/// path.Base
pub fn base(path: &str) -> &str {
    if path.is_empty() {
        return ".";
    }
    let path = path.trim_end_matches('/');
    match path.rsplit('/').next() {
        Some("") | None => "/",
        Some(name) => name,
    }
}
fn ios_path(path: &str) -> String {
    if path.is_empty() { "" } else { base(path) }.into()
}
/// A file of a package as `package:name/path`, wherever that package lay when it was built.
fn dart_path(path: &str) -> String {
    let hosted = || {
        let (_, rest) = path.split_once("/hosted/")?;
        let (directory, rest) = rest.split_once('/')?.1.split_once('/')?;
        let package = directory.split_once('-')?.0;
        Some((package, rest.strip_prefix("lib/")?))
    };
    let local = || {
        let (package, rest) = path.split_once("/packages/")?.1.split_once('/')?;
        Some((package, rest.strip_prefix("lib/")?))
    };
    let named = |p: &(&str, &str)| !p.0.is_empty();
    if let Some((package, rest)) = hosted().filter(named).or_else(|| local().filter(named)) {
        return format!("package:{package}/{rest}");
    }
    if path.starts_with('/')
        && let Some(i) = path.rfind("/lib/")
    {
        return path[path[..i].rfind('/').unwrap_or(i)..].to_owned();
    }
    path.to_owned()
}

fn compile(file: &object::File, image: debug::Image) -> std::result::Result<Vec<u8>, String> {
    let endian = if file.is_little_endian() {
        RunTimeEndian::Little
    } else {
        RunTimeEndian::Big
    };
    let sections = DwarfSections::load(|section: SectionId| {
        file.section_by_name(section.name())
            .map_or(Ok(Cow::Borrowed(&[][..])), |s| s.uncompressed_data())
    })
    .map_err(|e: object::Error| format!("reading DWARF: {e}"))?;
    let mut dwarf = sections.borrow(|s| EndianSlice::new(s, endian));
    debug::build(&mut dwarf, image)
}
/// The index of one dSYM slice, that of the build `id` names.
pub fn ios_index(data: &[u8], id: &str) -> std::result::Result<Vec<u8>, String> {
    let slices = slices(data).map_err(|e| format!("reading Mach-O: {e}"))?;
    let slice = slices
        .into_iter()
        .find(|slice| uuid(slice).as_deref() == Some(id))
        .ok_or("no slice of this build in the dSYM")?;
    let file = object::File::parse(slice).map_err(|e| format!("not a Mach-O file: {e}"))?;
    let text = file
        .segments()
        .find(|s| s.name().ok().flatten() == Some("__TEXT"))
        .map_or(0, |s| s.address());
    compile(
        &file,
        debug::Image {
            magic: IOS,
            bases: [text, 0],
            id,
            path: ios_path,
        },
    )
}
pub fn dart_index(data: &[u8]) -> std::result::Result<Vec<u8>, String> {
    let file = object::File::parse(data).map_err(|e| format!("not an ELF file: {e}"))?;
    let mut bases = [0; 2];
    for symbol in file.symbols() {
        match symbol.name() {
            Ok(ISOLATE) => bases[0] = symbol.address(),
            Ok(VM) => bases[1] = symbol.address(),
            _ => {}
        }
    }
    let id = super::elf::read_build_id(data)?;
    compile(
        &file,
        debug::Image {
            magic: DART,
            bases,
            id: &id,
            path: dart_path,
        },
    )
}

fn compiled(
    file: &str,
    magic: [u8; 8],
    build: impl FnOnce(&[u8]) -> std::result::Result<Vec<u8>, String>,
) -> Option<Arc<Artifact>> {
    let valid = if magic == IOS {
        |data: &[u8]| debug::valid(data, IOS)
    } else {
        |data: &[u8]| debug::valid(data, DART)
    };
    cache::index(&index(file), valid, || {
        build(&cache::read(file)?).map_err(|e| Fail::Broken(format!("building {file}: {e}")))
    })
}

/// ParseUint with its range error ignored.
fn offset(hex: &str) -> u64 {
    u64::from_str_radix(hex, 16).unwrap_or(u64::MAX)
}
/// An iOS or Dart crash with its frames resolved, up to 50 of them, below the text before the
/// crash dump. Anything else comes back as it is.
pub fn resolve(project: &str, raw: &str, language: &str) -> String {
    static IOS_FRAME: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"^[\t\n\f\r ]*#[0-9]+[\t\n\f\r ]+([0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12})[\t\n\f\r ]+0x([0-9a-fA-F]+)[\t\n\f\r ]*(.*)$").unwrap()
    });
    static DART_FRAME: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"^[\t\n\f\r ]*#[0-9]+[\t\n\f\r ]+abs[\t\n\f\r ]+[0-9a-fA-F]+(?:[\t\n\f\r ]+virt[\t\n\f\r ]+[0-9a-fA-F]+)?[\t\n\f\r ]+(_kDart(?:Isolate|Vm)SnapshotInstructions)\+0x([0-9a-fA-F]+)").unwrap()
    });
    static BUILD: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"build_id:[\t\n\f\r ]*'([0-9a-fA-F]+)'").unwrap());
    static ARCH: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"os:[\t\n\f\r ]*[^\t\n\f\r ]+[\t\n\f\r ]+arch:[\t\n\f\r ]*([^\t\n\f\r ]+)")
            .unwrap()
    });
    let mut frames: Vec<(String, Vec<String>)> = vec![];
    if matches!(language, "ios" | "swift") {
        let mut images: HashMap<String, Option<Arc<Artifact>>> = HashMap::new();
        for frame in raw
            .split('\n')
            .filter_map(|l| IOS_FRAME.captures(l))
            .take(50)
        {
            let (id, offset, image) = (normalize(&frame[1]), offset(&frame[2]), frame[3].trim());
            let label = if image.is_empty() { &id[..8] } else { image };
            let label = format!("{label}+0x{offset:x}");
            let image = images.entry(id.clone()).or_insert_with(|| {
                compiled(&ios_key(project, &id), IOS, |data| ios_index(data, &id))
            });
            let lines = image.as_ref().map_or(vec![], |image| {
                let data = image.index();
                debug::lookup(data, IOS, debug::base(data, false).wrapping_add(offset))
            });
            frames.push((label, lines))
        }
    } else {
        let mut found = raw
            .split('\n')
            .filter_map(|l| DART_FRAME.captures(l))
            .take(50)
            .peekable();
        if found.peek().is_some() {
            let first = |pattern: &Regex| {
                raw.split('\n')
                    .find_map(|l| Some(pattern.captures(l)?[1].to_owned()))
            };
            let image = first(&BUILD).zip(first(&ARCH)).and_then(|(id, arch)| {
                let file = dart_key(project, &normalize(&id), &trace_architecture(&arch));
                compiled(&file, DART, dart_index)
            });
            for frame in found {
                let offset = offset(&frame[2]);
                let lines = image.as_ref().map_or(vec![], |image| {
                    let data = image.index();
                    match debug::base(data, &frame[1] == VM) {
                        0 => vec![],
                        base => debug::lookup(data, DART, base.wrapping_add(offset)),
                    }
                });
                frames.push((format!("{}+{offset:x}", &frame[1]), lines))
            }
        }
    }
    if frames.is_empty() {
        return raw.to_owned();
    }
    let preamble = raw
        .split('\n')
        .take_while(|line| !line.trim().starts_with("***"))
        .collect::<Vec<_>>()
        .join("\n");
    let mut result = preamble.trim_end_matches('\n').to_owned();
    let lines = frames
        .into_iter()
        .flat_map(|(label, lines)| if lines.is_empty() { vec![label] } else { lines });
    for (n, line) in lines.take(50).enumerate() {
        if !result.is_empty() {
            result.push('\n')
        }
        result.push_str(&format!("#{n}  {line}"))
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn paths_are_those_go_prints() {
        for (path, want) in [
            (
                "/Users/x/flutter/packages/flutter/lib/src/rendering/proxy_box.dart",
                "package:flutter/src/rendering/proxy_box.dart",
            ),
            (
                "/Users/x/.pub-cache/hosted/pub.dev/http-1.2.0/lib/src/client.dart",
                "package:http/src/client.dart",
            ),
            ("/home/x/shop/lib/main.dart", "/shop/lib/main.dart"),
            (
                "org-dartlang-sdk:///sdk/lib/core/list.dart",
                "org-dartlang-sdk:///sdk/lib/core/list.dart",
            ),
            ("/x/packages//lib/a.dart", "//lib/a.dart"),
            ("", ""),
        ] {
            assert_eq!(dart_path(path), want, "{path}");
        }
        for (path, want) in [
            ("/a/b/Cart.swift", "Cart.swift"),
            ("", ""),
            ("/a/b/", "b"),
            ("/", "/"),
        ] {
            assert_eq!(ios_path(path), want, "{path}");
        }
    }
}
