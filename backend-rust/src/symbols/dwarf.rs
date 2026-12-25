//! Crashes of iOS and Dart apps, symbolicated with the debug files uploaded for their build.

use std::{
    collections::HashMap,
    sync::{Arc, LazyLock},
};

use addr2line::gimli::EndianSlice;
use object::{Object, ObjectSegment, ObjectSymbol};
use regex::Regex;

use super::{
    base, binary,
    cache::{self, Artifact, Fail},
    debug::{self, Image, Magic},
    debug_files::{architecture, dart_key, hex_digits, ios_key},
    index,
};

const IOS: Magic = *b"TWIO\x01\0\0\0";
const DART: Magic = *b"TWDF\x03\0\0\0";
const ISOLATE: &str = "_kDartIsolateSnapshotInstructions";
const VM: &str = "_kDartVmSnapshotInstructions";
const MAX_FRAMES: usize = 50;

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

fn compile(file: &object::File, image: Image) -> Result<Vec<u8>, String> {
    let sections = binary::dwarf(file)?;
    let endian = binary::endian(file);
    let mut dwarf = sections.borrow(|section| EndianSlice::new(section, endian));
    debug::build(&mut dwarf, image)
}

/// The index of one dSYM slice, that of the build `id` names.
pub fn ios_index(data: &[u8], id: &str) -> Result<Vec<u8>, String> {
    let file = binary::slice(data, id)?;
    let text = file
        .segments()
        .find(|s| s.name().ok().flatten() == Some("__TEXT"))
        .map_or(0, |s| s.address());
    let image = Image {
        magic: IOS,
        bases: [text, 0],
        id,
        path: ios_path,
    };
    compile(&file, image)
}

pub fn dart_index(data: &[u8]) -> Result<Vec<u8>, String> {
    let file = binary::elf(data)?;
    let mut bases = [0; 2];
    for symbol in file.symbols() {
        match symbol.name() {
            Ok(ISOLATE) => bases[0] = symbol.address(),
            Ok(VM) => bases[1] = symbol.address(),
            _ => {}
        }
    }
    let image = Image {
        magic: DART,
        bases,
        id: &binary::build_id(&file),
        path: dart_path,
    };
    compile(&file, image)
}

fn compiled(
    file: &str,
    valid: fn(&[u8]) -> bool,
    build: impl FnOnce(&[u8]) -> Result<Vec<u8>, String>,
) -> Option<Arc<Artifact>> {
    cache::index(&index(file), valid, || {
        build(&cache::read(file)?).map_err(|e| Fail::Broken(format!("building {file}: {e}")))
    })
}

/// A frame as the crash names it, and the lines of source it stands for.
struct Frame {
    label: String,
    lines: Vec<String>,
}

/// An iOS or Dart crash with its frames resolved, up to 50 of them, below the text before the
/// crash dump. Anything else comes back as it is.
pub fn resolve(project: &str, raw: &str, language: &str) -> String {
    let frames = match language {
        "ios" | "swift" => ios_frames(project, raw),
        _ => dart_frames(project, raw),
    };
    if frames.is_empty() {
        return raw.to_owned();
    }
    let preamble: Vec<&str> = raw
        .split('\n')
        .take_while(|line| !line.trim().starts_with("***"))
        .collect();
    let mut result = preamble.join("\n").trim_end_matches('\n').to_owned();
    let lines = frames.into_iter().flat_map(
        |Frame { label, lines }| {
            if lines.is_empty() { vec![label] } else { lines }
        },
    );
    for (n, line) in lines.take(MAX_FRAMES).enumerate() {
        if !result.is_empty() {
            result.push('\n');
        }
        result.push_str(&format!("#{n}  {line}"));
    }
    result
}

/// `#0  <build id> 0x<offset> <image>`
fn ios_frames(project: &str, raw: &str) -> Vec<Frame> {
    static FRAME: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"^[\t\n\f\r ]*#[0-9]+[\t\n\f\r ]+([0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12})[\t\n\f\r ]+0x([0-9a-fA-F]+)[\t\n\f\r ]*(.*)$").unwrap()
    });
    let mut images: HashMap<String, Option<Arc<Artifact>>> = HashMap::new();
    raw.split('\n')
        .filter_map(|line| FRAME.captures(line))
        .take(MAX_FRAMES)
        .map(|frame| {
            let (id, offset, name) = (hex_digits(&frame[1]), offset(&frame[2]), frame[3].trim());
            let name = if name.is_empty() { &id[..8] } else { name };
            let label = format!("{name}+0x{offset:x}");
            let image = images.entry(id).or_insert_with_key(|id| {
                compiled(
                    &ios_key(project, id),
                    |index| debug::valid(index, IOS),
                    |data| ios_index(data, id),
                )
            });
            let lines = image.as_ref().map_or(vec![], |image| {
                let index = image.index();
                let [text, _] = debug::bases(index);
                debug::lookup(index, IOS, text.wrapping_add(offset))
            });
            Frame { label, lines }
        })
        .collect()
}

/// `#00 abs … virt … _kDartIsolateSnapshotInstructions+0x<offset>`, below a header that names
/// the build and its architecture.
fn dart_frames(project: &str, raw: &str) -> Vec<Frame> {
    static FRAME: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"^[\t\n\f\r ]*#[0-9]+[\t\n\f\r ]+abs[\t\n\f\r ]+[0-9a-fA-F]+(?:[\t\n\f\r ]+virt[\t\n\f\r ]+[0-9a-fA-F]+)?[\t\n\f\r ]+(_kDart(?:Isolate|Vm)SnapshotInstructions)\+0x([0-9a-fA-F]+)").unwrap()
    });
    static BUILD: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"build_id:[\t\n\f\r ]*'([0-9a-fA-F]+)'").unwrap());
    static ARCH: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"os:[\t\n\f\r ]*[^\t\n\f\r ]+[\t\n\f\r ]+arch:[\t\n\f\r ]*([^\t\n\f\r ]+)")
            .unwrap()
    });
    let frames: Vec<_> = raw
        .split('\n')
        .filter_map(|line| FRAME.captures(line))
        .take(MAX_FRAMES)
        .collect();
    if frames.is_empty() {
        return vec![];
    }
    let first = |pattern: &Regex| {
        raw.split('\n')
            .find_map(|line| Some(pattern.captures(line)?[1].to_owned()))
    };
    let image = first(&BUILD).zip(first(&ARCH)).and_then(|(id, arch)| {
        let file = dart_key(project, &hex_digits(&id), &architecture(&arch)?);
        compiled(&file, |index| debug::valid(index, DART), dart_index)
    });
    frames
        .into_iter()
        .map(|frame| {
            let (snapshot, offset) = (&frame[1], offset(&frame[2]));
            let lines = image.as_ref().map_or(vec![], |image| {
                let index = image.index();
                let [isolate, vm] = debug::bases(index);
                match if snapshot == VM { vm } else { isolate } {
                    0 => vec![],
                    base => debug::lookup(index, DART, base.wrapping_add(offset)),
                }
            });
            let label = format!("{snapshot}+{offset:x}");
            Frame { label, lines }
        })
        .collect()
}

/// Hex digits as a number; more than fit in one are no address of any image.
fn offset(hex: &str) -> u64 {
    u64::from_str_radix(hex, 16).unwrap_or(u64::MAX)
}

#[cfg(test)]
mod tests {
    use super::{dart_path, ios_path};

    #[test]
    fn paths_do_not_depend_on_the_build_machine() {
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
