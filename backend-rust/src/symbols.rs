use super::*;
pub mod dwarf;
use axum::extract::{FromRequest, Multipart};
use opentelemetry_proto::tonic::common::v1::KeyValue;
use regex::Regex;
use std::{
    collections::BTreeMap,
    path::{Path, PathBuf},
    sync::LazyLock,
};

type Ids = BTreeMap<String, String>;
fn directory(project: &str) -> PathBuf {
    PathBuf::new().join("sourcemaps").join(project)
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
    storage::write(file, bytes).map_err(internal)
}
pub async fn upload(app: Arc<App>, req: Request, token: String) -> Result<Response> {
    if token.is_empty() {
        return Ok(reject_unread(err(401, "")));
    }
    let lookup = app.clone();
    let project = match tokio::task::spawn_blocking(move || -> Result<String> {
        lookup
            .db()?
            .query_row(
                "SELECT id FROM projects WHERE source_map_token=?",
                [token],
                |r| r.get(0),
            )
            .optional()?
            .ok_or(err(401, ""))
    })
    .await
    .map_err(internal)?
    {
        Ok(project) => project,
        Err(error) => return Ok(reject_unread(error)),
    };
    let Ok(permit) = app.upload_gate.acquire().await else {
        return Ok(reject_unread(err(
            503,
            "upload queue saturated, retry later",
        )));
    };
    let native = req.uri().path() == "/api/symbols/upload";
    let mut symbols = dwarf::Upload::default();
    let mut build = String::new();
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
        if native && field.name() == Some("arch") {
            symbols.arch = field.text().await.map_err(parse_error)?;
            continue;
        }
        if native && field.name() == Some("debug_id") {
            symbols.debug_id = field.text().await.map_err(parse_error)?;
            continue;
        }
        if native && field.name() == Some("proguard_uuid") {
            build = field.text().await.map_err(parse_error)?;
            continue;
        }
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
        if !native
            && !matches!(
                file.rsplit_once('.').map(|p| p.1),
                Some("map" | "js" | "cjs" | "mjs")
            )
        {
            continue;
        }
        let bytes = field.bytes().await.map_err(parse_error)?;
        if native {
            if bytes.len() > 200 << 20 {
                return Err(err(400, &format!("File {file} exceeds 200MB limit")));
            }
        } else if bytes.len() > 50 << 20 {
            return Err(err(400, &format!("File {file} exceeds 50MB limit")));
        }
        files.push((file, bytes));
    }
    if !present {
        return Err(err(400, "No files uploaded"));
    }
    tokio::task::spawn_blocking(move || {
        let _permit=permit;
        let mut uploaded = 0;
        for (file, bytes) in files {
            if native {
                if dwarf::macho(&bytes){dwarf::ios(&project,&file,&bytes)?; uploaded+=1; continue;}
                let looks=String::from_utf8_lossy(&bytes[..bytes.len().min(65536)]).lines().take(401)
                  .any(|l|l.starts_with("# compiler: R8") || class_line(l));
                if !looks {
                    if file.ends_with(".symbols"){symbols.dart(&project,&file,&bytes)?; uploaded+=1;}
                    continue
                }
                if build.is_empty(){return Err(err(400,&format!("no proguard_uuid for {file}; pass a 'proguard_uuid' field (the build UUID)")))}
                let path=mapping(&project,&build).ok_or_else(||validation(&format!("invalid proguard_uuid {build:?} for {file}")))?;
                if !String::from_utf8_lossy(&bytes).lines().any(class_line){return Err(validation(&format!("{file} is not a valid R8/ProGuard mapping")))}
                write(&path,&bytes)?;
                uploaded+=1;
                continue;
            }
            uploaded+=1;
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
    resolve_stack(project, stack, ids, otel, false)
}
pub fn recording(project: &str, stack: &str, ids: Option<&Ids>) -> String {
    resolve_stack(project, stack, ids, true, true)
}
fn resolve_stack(
    project: &str,
    stack: &str,
    ids: Option<&Ids>,
    otel: bool,
    preserve_unmapped: bool,
) -> String {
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
                    let bytes = storage::read(base.join(candidate)).ok()?;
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
    if preserve_unmapped && resolved == 0 {
        return stack.to_owned();
    }
    output.join("\n")
}

fn class_line(line: &str) -> bool {
    line.strip_suffix(':')
        .and_then(|l| l.split_once(" -> "))
        .is_some_and(|(a, b)| {
            [a, b]
                .iter()
                .all(|s| !s.is_empty() && !s.contains(char::is_whitespace))
        })
}
fn mapping(project: &str, build: &str) -> Option<PathBuf> {
    let id: String = build
        .chars()
        .filter(|c| c.is_ascii_hexdigit() || *c == '-')
        .collect();
    if id.is_empty() {
        return None;
    }
    Some(
        PathBuf::new()
            .join("androidmappings")
            .join(project)
            .join(format!("{id}.txt")),
    )
}
pub fn android(project: &str, build: &str, stack: &str) -> String {
    if build.is_empty() || !stack.lines().any(|l| l.trim_start().starts_with("at ")) {
        return stack.into();
    }
    let Some(data) =
        mapping(project, build).and_then(|p| String::from_utf8(storage::read(p).ok()?).ok())
    else {
        return stack.into();
    };
    let mapper = proguard::ProguardMapper::from(data.as_str());
    static CLASS: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"[a-zA-Z_$][a-zA-Z0-9_$]*(?:\.[a-zA-Z_$][a-zA-Z0-9_$]*)*").unwrap()
    });
    let mut output = Vec::new();
    let mut emitted = 0;
    for line in stack.trim_end_matches('\n').split('\n') {
        if emitted < 50
            && let Some(frame) = proguard::StackFrame::try_parse(line.as_bytes())
        {
            let indent = &line[..line.len() - line.trim_start().len()];
            let before = emitted;
            for original in mapper.remap_frame(&frame) {
                output.push(format!("{indent}{original}"));
                emitted += 1;
            }
            if emitted != before {
                continue;
            }
        }
        output.push(
            CLASS
                .replace_all(line, |c: &regex::Captures| {
                    mapper.remap_class(&c[0]).unwrap_or(&c[0]).to_owned()
                })
                .into_owned(),
        )
    }
    let result = output.join("\n");
    if result == stack.trim_end_matches('\n') {
        stack.into()
    } else {
        result
    }
}
