//! The files of `/api/symbols/upload`: what kind each is, which build it belongs to, and where
//! it is kept.

use super::{android_key, binary, index, r8, replaced};
use crate::{
    error::{Result, err, internal, validation},
    storage,
};

const FILE_LIMIT: usize = 200 << 20;

/// The text fields sent with the files, empty when left out.
pub struct Fields {
    pub arch: String,
    pub debug_id: String,
    pub proguard_uuid: String,
}

/// Stores a file under the build it belongs to; false for a file of no kind this server reads.
pub fn store(project: &str, fields: &Fields, file: &str, bytes: &[u8]) -> Result<bool> {
    if bytes.len() > FILE_LIMIT {
        return Err(err(400, &format!("File {file} exceeds 200MB limit")));
    }
    let keys = if binary::is_macho(bytes) {
        dsym_keys(project, file, bytes)?
    } else if r8::looks_like(bytes) {
        vec![mapping_key(project, fields, file, bytes)?]
    } else if file.ends_with(".symbols") {
        vec![flutter_key(project, fields, file, bytes)?]
    } else {
        return Ok(false);
    };
    for key in keys {
        storage::write(&key, bytes).map_err(internal)?;
        replaced(&index(&key));
    }
    Ok(true)
}

/// One key for each architecture in the dSYM.
fn dsym_keys(project: &str, file: &str, bytes: &[u8]) -> Result<Vec<String>> {
    let builds = binary::uuids(bytes)
        .map_err(|e| validation(&format!("{file} is not a valid dSYM: {e}")))?;
    Ok(builds.iter().map(|id| ios_key(project, id)).collect())
}

fn mapping_key(project: &str, fields: &Fields, file: &str, bytes: &[u8]) -> Result<String> {
    let build = &fields.proguard_uuid;
    if build.is_empty() {
        let message =
            format!("no proguard_uuid for {file}; pass a 'proguard_uuid' field (the build UUID)");
        return Err(err(400, &message));
    }
    let key = android_key(project, build)
        .ok_or_else(|| validation(&format!("invalid proguard_uuid {build:?} for {file}")))?;
    if r8::Mapping::parse(bytes.to_vec()).is_empty() {
        let message = format!("{file} is not a valid R8/ProGuard mapping");
        return Err(validation(&message));
    }
    Ok(key)
}

fn flutter_key(project: &str, fields: &Fields, file: &str, bytes: &[u8]) -> Result<String> {
    let arch = if fields.arch.is_empty() {
        // Flutter names them app.android-arm64.symbols.
        let name = file.trim_end_matches(".symbols");
        name.rsplit_once('-').map_or("", |(_, arch)| arch)
    } else {
        &fields.arch
    };
    if arch.is_empty() {
        let message = format!("cannot determine arch for {file}; pass an 'arch' field");
        return Err(err(400, &message));
    }
    let arch = architecture(arch).ok_or_else(|| {
        let message = format!(
            "invalid arch {arch:?} for {file}; expected an architecture token like arm64, x64, arm, or ia32"
        );
        err(400, &message)
    })?;
    let noted = binary::elf(bytes)
        .and_then(|elf| binary::check(&elf).map(|()| binary::build_id(&elf)))
        .map_err(|e| validation(&format!("{file} is not a valid Dart symbols file: {e}")))?;
    let (sent, noted) = (hex_digits(&fields.debug_id), hex_digits(&noted));
    let id = match (sent.as_str(), noted.as_str()) {
        ("", "") => {
            let message = format!(
                "no debug_id for {file}; the file has no build-id note, so pass a 'debug_id' field (the Mach-O UUID)"
            );
            return Err(err(400, &message));
        }
        (sent, "") => sent,
        ("", noted) => noted,
        (sent, noted) if sent == noted => noted,
        (sent, noted) => {
            let message =
                format!("debug_id {sent} does not match the build-id note {noted} in {file}");
            return Err(validation(&message));
        }
    };
    Ok(dart_key(project, id, &arch))
}

pub fn ios_key(project: &str, id: &str) -> String {
    format!("iossymbols/{project}/{id}.dsym")
}

pub fn dart_key(project: &str, id: &str, arch: &str) -> String {
    format!("dartsymbols/{project}/{id}-{arch}.symbols")
}

/// A build id without the dashes and the case it was written in.
pub fn hex_digits(id: &str) -> String {
    id.chars()
        .filter(char::is_ascii_hexdigit)
        .map(|c| c.to_ascii_lowercase())
        .collect()
}

/// The name an architecture is stored under; None for what cannot be one.
pub fn architecture(name: &str) -> Option<String> {
    let name = name.trim().to_ascii_lowercase();
    if name.is_empty() || !name.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_') {
        return None;
    }
    Some(match name.as_str() {
        "x86_64" | "amd64" => "x64".into(),
        "aarch64" => "arm64".into(),
        "armv7" => "arm".into(),
        "x86" | "i386" => "ia32".into(),
        _ => name,
    })
}
