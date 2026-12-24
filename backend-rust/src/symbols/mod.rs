//! Source maps, dSYMs, Dart symbols and R8 mappings: their upload, and the stacks they make
//! readable again.

mod binary;
mod cache;
mod debug;
mod debug_files;
pub mod dwarf;
mod flat;
mod form;
mod javascript;
mod jsstack;
mod mapfile;
mod r8;
mod scopes;
mod spool;
mod upload;

use std::env;

pub use cache::stats;
pub use javascript::{ids, js, recording, resolve};
pub use jsstack::canonicalize;
pub use upload::routes;

use crate::{monitoring, storage};
use cache::Artifact;

/// Where the index compiled from an uploaded file is kept.
fn index(file: &str) -> String {
    let base = [".map", ".txt", ".symbols", ".dsym"]
        .iter()
        .find_map(|kind| file.strip_suffix(kind))
        .unwrap_or(file);
    format!("{base}.tw")
}

/// The file of this index was uploaded again. An index is read before the file, so the old one
/// has to go from everywhere it is kept, and from memory last: a build could still pick it up.
fn replaced(index: &str) {
    if let Err(error) = storage::delete(index) {
        monitoring::capture_error(
            &format!("deleting the stale index {index}"),
            &error.to_string(),
        );
    }
    cache::drop_from_disk(index);
    cache::invalidate(index);
}

/// Forgets what memory holds of an uploaded file.
pub fn invalidate(file: &str) {
    cache::invalidate(&index(file));
}

/// The last element of a path, as uploads and frames name their files.
fn base(path: &str) -> &str {
    if path.is_empty() {
        return ".";
    }
    match path.trim_end_matches('/').rsplit('/').next() {
        Some("") | None => "/",
        Some(name) => name,
    }
}

/// Reads the settings of the Go server's symbolicator, so that a typo in them is still refused.
/// They choose between implementations of which this server has one.
pub fn check_settings() -> anyhow::Result<()> {
    let setting = |key| env::var(key).unwrap_or_default();
    match setting("SOURCEMAP_CACHE_TYPE").as_str() {
        "" | "memory" => {}
        "disk" => eprintln!(
            "WARNING: SOURCEMAP_CACHE_TYPE=disk is not available in this build; source maps use the memory cache (SOURCEMAP_DISK_CACHE_PATH and SOURCEMAP_DISK_CACHE_MAX_MB are ignored)"
        ),
        other => anyhow::bail!("unknown SOURCEMAP_CACHE_TYPE: {other}"),
    }
    match setting("SYMBOLICATOR_PARSER").as_str() {
        "" | "scan" | "goja" | "oxc" => Ok(()),
        other => anyhow::bail!(
            "symbolicator parser init failed: scopes: unknown bundle parser {other:?} (available: oxc, scan)"
        ),
    }
}

/// Where the R8 mapping of a build is kept; None for an id without anything of a UUID in it.
fn android_key(project: &str, build: &str) -> Option<String> {
    let id: String = build
        .chars()
        .filter(|c| c.is_ascii_hexdigit() || *c == '-')
        .collect();
    (!id.is_empty()).then(|| format!("androidmappings/{project}/{id}.txt"))
}

/// An Android stack trace with its names restored, or as it is without a mapping for its build.
pub fn android(project: &str, build: &str, stack: &str) -> String {
    if !r8::is_trace(stack) {
        return stack.into();
    }
    let found = android_key(project, build).and_then(|file| {
        cache::get(&index(&file), |_| {
            Ok(Artifact::Mapping(r8::Mapping::parse(cache::read(&file)?)))
        })
    });
    let Some(Artifact::Mapping(mapping)) = found.as_deref() else {
        return stack.into();
    };
    let retraced = mapping.retrace(stack);
    let retraced = retraced.trim_end_matches('\n');
    if retraced.is_empty() || retraced == stack.trim_end_matches('\n') {
        return stack.into();
    }
    retraced.into()
}

#[cfg(test)]
mod index_tests {
    use sha2::{Digest, Sha256};

    use super::{dwarf, mapfile};

    /// The Go server checks the same list (backend/app/symbolicator/index_contract_test.go):
    /// the servers share one bucket, so either has to write the index the other would have.
    #[test]
    fn indexes_match_the_contract() {
        let root = concat!(env!("CARGO_MANIFEST_DIR"), "/../backend/app/symbolicator/");
        let list = std::fs::read_to_string(format!("{root}testdata/indexes.sha256")).unwrap();
        assert!(list.lines().count() > 10);
        for line in list.lines() {
            let (want, path) = line.split_once("  ").unwrap();
            let data = std::fs::read(format!("{root}{path}")).unwrap();
            let index = if let Some(bundle) = path.strip_suffix(".map") {
                let bundle = std::fs::read(format!("{root}{bundle}")).unwrap_or_default();
                mapfile::build(&data, &bundle)
            } else if path.ends_with(".dsym") {
                let build = if path.ends_with("shop.dsym") {
                    "4c4c448055553144a101f12b7a1daa02"
                } else {
                    "2dd71042118432be8f92dd4e3d3fe24a"
                };
                dwarf::ios_index(&data, build)
            } else {
                dwarf::dart_index(&data)
            };
            let got = index.map(|index| hex::encode(Sha256::digest(index)));
            assert_eq!(got.as_deref(), Ok(want), "{path}");
        }
    }
}
