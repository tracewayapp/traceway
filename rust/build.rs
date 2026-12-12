use std::{env, fs, path::PathBuf};

fn main() {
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
