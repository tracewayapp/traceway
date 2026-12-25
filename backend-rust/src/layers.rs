//! Holds the code to its layers: controllers answer requests, repositories have the SQL, models are
//! what both speak about. AGENTS.md, "Experimental Rust Backend", describes them.

use std::{
    collections::BTreeSet,
    fs,
    path::{Path, PathBuf},
};

use regex::Regex;

/// Everything from here on is a test, which may do as it likes.
const TESTS: &str = "#[cfg(test)]\nmod ";
const TELEMETRY: &str = "repositories/telemetry";

struct Source {
    path: String,
    /// The first folder of the path, or the name of a file outside any.
    layer: String,
    code: String,
}

fn root() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("src")
}

fn collect(folder: &Path, sources: &mut Vec<Source>) {
    for entry in fs::read_dir(folder).unwrap() {
        let path = entry.unwrap().path();
        if path.is_dir() {
            collect(&path, sources);
            continue;
        }
        let name = path.strip_prefix(root()).unwrap().to_str().unwrap();
        if !name.ends_with(".rs") || name.ends_with("tests.rs") || name.ends_with("fixture.rs") {
            continue;
        }
        let text = fs::read_to_string(&path).unwrap();
        let code = text.split(TESTS).next().unwrap().lines();
        let code: Vec<_> = code.filter(|l| !l.trim_start().starts_with("//")).collect();
        let layer = name.split('/').next().unwrap().trim_end_matches(".rs");
        sources.push(Source {
            path: name.into(),
            layer: layer.into(),
            code: code.join("\n"),
        });
    }
}

/// The files that `pattern` occurs in, except those of the layers that may have it.
fn offenders(pattern: &str, allowed: &[&str]) -> Vec<String> {
    let mut sources = Vec::new();
    collect(&root(), &mut sources);
    assert!(sources.len() > 300, "only {} files found", sources.len());
    let pattern = Regex::new(pattern).unwrap();
    sources
        .into_iter()
        .filter(|s| s.path != "layers.rs" && !allowed.contains(&s.layer.as_str()))
        .filter(|s| pattern.is_match(&s.code))
        .map(|s| s.path)
        .collect()
}

/// `crate::x`, also as a branch of `use crate::{…}`, where rustfmt puts it on a line of its own.
fn uses(modules: &str) -> String {
    format!(r"crate::(?:{modules})\b|(?m)^    (?:{modules})(?:::|,$)|use crate::\{{(?:{modules})\b")
}

const NONE: [String; 0] = [];

#[test]
fn sql_is_in_repositories() {
    let statement = r#""[^"]*\b(?:SELECT\s|INSERT (?:OR \w+ )?INTO |DELETE FROM |UPDATE \w+ SET )"#;
    let call = r"\.(?:prepare|prepare_cached|query_row|query_map|execute_batch)\(";
    // Besides them: opening and migrating databases, the one-time repairs of stored data, and what the
    // server asks a database about itself.
    let allowed = ["repositories", "db", "backfill", "monitoring"];
    assert_eq!(offenders(&format!("{statement}|{call}"), &allowed), NONE);
}

#[test]
fn only_the_router_knows_the_controllers() {
    let allowed = ["controllers", "server", "app"];
    assert_eq!(offenders(&uses("controllers"), &allowed), NONE);
}

/// Extensions, errors and self-monitoring deal with requests themselves.
#[test]
fn what_a_request_passes_is_not_known_below() {
    let allowed = [
        "app",
        "controllers",
        "error",
        "ext",
        "middleware",
        "monitoring",
        "server",
    ];
    assert_eq!(offenders(&uses("middleware"), &allowed), NONE);
}

#[test]
fn repositories_and_models_do_not_look_up() {
    let above = uses("app|controllers|ingest|middleware|notifications|oncall|server|services|slo");
    for layer in ["repositories", "models"] {
        let found = offenders(&format!(r"{above}|\baxum::"), &[]);
        let found: Vec<_> = found.iter().filter(|p| p.starts_with(layer)).collect();
        assert!(found.is_empty(), "{found:?}");
    }
    let found = offenders(&uses("repositories|db"), &[]);
    let found: Vec<_> = found.iter().filter(|p| p.starts_with("models/")).collect();
    assert!(found.is_empty(), "{found:?}");
}

#[test]
fn a_build_picks_its_database_in_few_places() {
    let switch = r#"feature = "(?:duckdb|pgch)""#;
    let allowed = [
        "app",
        "backfill",
        "db",
        "error",
        "ext",
        "lib",
        "monitoring",
        "repositories",
        "server",
    ];
    assert_eq!(offenders(switch, &allowed), NONE);
    let inside = offenders(r#"cfg!\(.*feature = "#, &[]);
    let inside: Vec<_> = inside.iter().filter(|p| p.starts_with(TELEMETRY)).collect();
    assert!(
        inside.is_empty(),
        "belongs in the folder of a database: {inside:?}"
    );
}

#[test]
fn every_telemetry_database_has_the_same_files() {
    let files = |store: &str| -> BTreeSet<_> {
        let folder = fs::read_dir(root().join(TELEMETRY).join(store)).unwrap();
        let name = |path: PathBuf| path.file_stem().unwrap().to_owned();
        folder.map(|entry| name(entry.unwrap().path())).collect()
    };
    assert_eq!(files("sqlite"), files("clickhouse"));
    assert_eq!(files("sqlite"), files("duckdb"));
}
