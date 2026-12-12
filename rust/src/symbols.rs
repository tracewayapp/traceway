use super::*;
use axum::extract::{FromRequest, Multipart};
use opentelemetry_proto::tonic::common::v1::KeyValue;
use regex::Regex;
use std::{
    collections::BTreeMap,
    io::Write,
    path::{Path, PathBuf},
    sync::LazyLock,
};

type Ids = BTreeMap<String, String>;
fn directory(project: &str) -> PathBuf {
    PathBuf::from(env::var("STORAGE_PATH").unwrap_or_else(|_| "storage".into()))
        .join("sourcemaps")
        .join(project)
}
fn normalize(s: &str) -> Option<String> {
    let s = s.trim();
    let id = Uuid::parse_str(s).ok()?.to_string();
    id.eq_ignore_ascii_case(s).then_some(id)
}
fn debug_id(file: &str, bytes: &[u8]) -> Option<String> {
    if file.ends_with(".map") {
        let doc: Value = serde_json::from_slice(bytes).ok()?;
        return ["debugId", "debug_id"]
            .into_iter()
            .find_map(|k| normalize(doc[k].as_str()?));
    }
    static MARKER: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"//[#@] debugId=([0-9a-fA-F-]{36})").unwrap());
    let tail = String::from_utf8_lossy(&bytes[bytes.len().saturating_sub(4096)..]);
    normalize(&MARKER.captures(&tail)?[1])
}
fn write(file: &Path, bytes: &[u8]) -> Result<()> {
    let dir = file.parent().ok_or_else(invalid)?;
    std::fs::create_dir_all(dir).map_err(internal)?;
    let mut tmp = tempfile::NamedTempFile::new_in(dir).map_err(internal)?;
    tmp.write_all(bytes).map_err(internal)?;
    tmp.persist(file).map_err(internal)?;
    Ok(())
}
pub async fn upload(app: Arc<App>, req: Request, token: String) -> Result<Response> {
    if token.is_empty() {
        return Err(err(401, ""));
    }
    let project = tokio::task::spawn_blocking(move || -> Result<String> {
        app.db()?
            .query_row(
                "SELECT id FROM projects WHERE source_map_token=?",
                [token],
                |r| r.get(0),
            )
            .optional()?
            .ok_or(err(401, ""))
    })
    .await
    .map_err(internal)??;
    let base = directory(&project);
    let mut form = Multipart::from_request(req, &())
        .await
        .map_err(|_| invalid())?;
    let mut present = false;
    let mut files = vec![];
    let parse_error = |e: axum::extract::multipart::MultipartError| {
        err(e.status().as_u16(), "Invalid multipart data")
    };
    while let Some(field) = form.next_field().await.map_err(parse_error)? {
        if field.name() != Some("files") {
            continue;
        }
        let Some(file) = field
            .file_name()
            .and_then(|n| Path::new(n).file_name())
            .and_then(|n| n.to_str())
            .map(String::from)
        else {
            continue;
        };
        present = true;
        if !matches!(
            file.rsplit_once('.').map(|p| p.1),
            Some("map" | "js" | "cjs" | "mjs")
        ) {
            continue;
        }
        let bytes = field.bytes().await.map_err(parse_error)?;
        if bytes.len() > 50 << 20 {
            return Err(err(400, &format!("File {file} exceeds 50MB limit")));
        }
        files.push((file, bytes));
    }
    if !present {
        return Err(err(400, "No files uploaded"));
    }
    tokio::task::spawn_blocking(move || {
        let uploaded = files.len();
        for (file, bytes) in files {
            write(&base.join(&file), &bytes)?;
            if let Some(id) = debug_id(&file, &bytes) {
                let suffix = if file.ends_with(".map") {
                    "js.map"
                } else {
                    "js"
                };
                write(
                    &base.join("by-debug-id").join(format!("{id}.{suffix}")),
                    &bytes,
                )?;
            }
        }
        Ok(Json(json!({"uploaded":uploaded})).into_response())
    })
    .await
    .map_err(internal)?
}

pub fn ids(kvs: &[KeyValue]) -> Option<Ids> {
    let data = kvs
        .iter()
        .find(|kv| kv.key == "traceway.debug_ids")?
        .value
        .as_ref()?;
    serde_json::from_str(&ingest::text(data)).ok()
}

pub fn js(language: &str, scope: &str) -> bool {
    matches!(
        language.to_lowercase().as_str(),
        "webjs" | "nodejs" | "javascript" | "typescript"
    ) || scope == "next.js"
        || scope.starts_with('@') && scope.contains('/')
}

pub fn resolve(project: &str, stack: &str, ids: Option<&Ids>, otel: bool) -> String {
    static FRAME: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"^(\s{4})(.+):(\d+):(\d+)$").unwrap());
    static V8: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"^\s*at (?:(.+?) \()?(.+:\d+:\d+)\)?$").unwrap());
    let base = directory(project);
    let mut maps = HashMap::new();
    let mut output: Vec<String> = vec![];
    let mut resolved = 0;
    for line in stack.split('\n') {
        let mut line = line.to_string();
        if otel && let Some(c) = V8.captures(&line) {
            output.push(format!(
                "{}()",
                c.get(1).map_or("anonymous", |m| m.as_str())
            ));
            line = format!("    {}", &c[2]);
        }
        if resolved < 50
            && let Some(frame) = FRAME.captures(&line)
        {
            let path = &frame[2];
            let name = path
                .split(['?', '#'])
                .next()
                .unwrap_or("")
                .rsplit('/')
                .next()
                .unwrap_or("");
            let id = ids
                .and_then(|m| m.get(path).or_else(|| m.get(name)))
                .and_then(|s| normalize(s));
            let alias = id.map(|id| format!("by-debug-id/{id}.js.map"));
            for candidate in alias.into_iter().chain([format!("{name}.map")]) {
                let map = maps.entry(candidate.clone()).or_insert_with(|| {
                    let bytes = std::fs::read(base.join(candidate)).ok()?;
                    sourcemap::decode_slice(&bytes).ok()
                });
                let Some(map) = map else { continue };
                let index = |i: usize| frame[i].parse::<u32>().ok()?.checked_sub(1);
                if let (Some(row), Some(col)) = (index(3), index(4))
                    && let Some(token) = map.lookup_token(row, col)
                    && token.has_source()
                    && token.get_dst_line() == row
                {
                    let location = format!(
                        "{}{}:{}:{}",
                        &frame[1],
                        token.get_source().unwrap_or("<unknown>"),
                        token.get_src_line().saturating_add(1),
                        token.get_src_col().saturating_add(1)
                    );
                    if let Some(function) = token.get_name().filter(|s| !s.is_empty())
                        && let Some(prev) = output.last_mut()
                        && prev.trim().ends_with("()")
                    {
                        *prev = format!(
                            "{}{function}()",
                            &prev[..prev.len() - prev.trim_start().len()]
                        );
                    }
                    line = location;
                    resolved += 1;
                }
                break;
            }
        }
        output.push(line);
    }
    output.join("\n")
}
