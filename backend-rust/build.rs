use std::{env, fs, path::PathBuf};

fn main() {
    // The line tables self-monitoring reads frames from, compressed: about 12 MB instead of 49.
    println!("cargo:rustc-link-arg-bins=-Wl,--compress-debug-sections=zlib");
    assets();
    let mut source = String::new();
    let store = if env::var_os("CARGO_FEATURE_DUCKDB").is_some() {
        "duckdb_telemetry"
    } else {
        "sqlite_telemetry"
    };
    let dirs = if env::var_os("CARGO_FEATURE_PGCH").is_some() {
        ["pg", "ch"]
    } else {
        ["sqlite", store]
    };
    for dir in dirs {
        let path = PathBuf::from("../backend/app/migrations")
            .join(dir)
            .canonicalize()
            .unwrap();
        println!("cargo:rerun-if-changed={}", path.display());
        let mut files = fs::read_dir(path)
            .unwrap()
            .map(|e| e.unwrap().path())
            .collect::<Vec<_>>();
        files.sort();
        source += &format!("const {}: &[(&str,&str)] = &[\n", dir.to_uppercase());
        for file in files {
            if let Some(name) = file
                .file_name()
                .unwrap()
                .to_str()
                .unwrap()
                .strip_suffix(".up.sql")
            {
                println!("cargo:rerun-if-changed={}", file.display());
                source += &format!("({name:?},include_str!({file:?})),\n");
            }
        }
        source += "];\n";
    }
    fs::write(
        PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("migrations.rs"),
        source,
    )
    .unwrap();
}

fn collect_assets(dir: &std::path::Path, files: &mut Vec<PathBuf>) {
    println!("cargo:rerun-if-changed={}", dir.display());
    for entry in fs::read_dir(dir).unwrap() {
        let entry = entry.unwrap();
        let kind = entry.file_type().unwrap();
        if kind.is_dir() {
            collect_assets(&entry.path(), files)
        } else if kind.is_file() {
            let path = entry.path();
            println!("cargo:rerun-if-changed={}", path.display());
            files.push(path)
        }
    }
}
fn assets() {
    // Go's localdist tag: another build of the dashboard than the committed one.
    println!("cargo:rerun-if-env-changed=TRACEWAY_FRONTEND_DIR");
    let root = PathBuf::from(
        env::var("TRACEWAY_FRONTEND_DIR").unwrap_or("../backend/static/frontend".into()),
    )
    .canonicalize()
    .expect("the dashboard's folder");
    println!("cargo:rerun-if-changed={}", root.display());
    let mut files = Vec::new();
    collect_assets(&root, &mut files);
    files.sort_by_cached_key(|f| f.to_str().unwrap().to_string());
    let mut source = String::from("static ASSETS:&[(&str,&[u8])]=&[\n");
    for path in files {
        let name = path
            .strip_prefix(&root)
            .unwrap()
            .to_str()
            .unwrap()
            .replace('\\', "/");
        source += &format!("({name:?},include_bytes!({path:?})),\n");
    }
    source += "];\n";
    fs::write(
        PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("assets.rs"),
        source,
    )
    .unwrap();
}
