use super::*;
pub mod dwarf;
mod dwarf_check;
mod elf;
mod form;
mod jsstack;
mod macho;
mod spool;
pub use jsstack::canonicalize;
use opentelemetry_proto::tonic::common::v1::KeyValue;
use regex::Regex;
use spool::Spool;
use std::{
    collections::{BTreeMap, BTreeSet},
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
        let doc: Value = crate::go_json::from_slice(bytes).ok()?;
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
    storage::write(file, bytes).map_err(internal)?;
    invalidate(file);
    drop_index(&index(file));
    Ok(())
}
/// Where the Go server keeps the index it compiles from an uploaded file.
fn index(file: &Path) -> PathBuf {
    let name = file.to_string_lossy();
    let base = [".map", ".txt", ".symbols", ".dsym"]
        .iter()
        .find_map(|kind| name.strip_suffix(kind))
        .unwrap_or(&name);
    format!("{base}.tw").into()
}
/// Go reads its index before the uploaded file, so an old one would hide this upload from it.
fn drop_index(index: &Path) {
    if let Err(e) = storage::delete(index) {
        monitoring::capture_error(
            &format!("deleting the stale index {}", index.display()),
            &e.to_string(),
        )
    }
}

// Decoded source maps shared across requests, bounded like Go's
// SOURCEMAP_CACHE_MAX_ENTRIES / SOURCEMAP_CACHE_MAX_BYTES_MB (sized by file length).
struct MapCache {
    entries: HashMap<PathBuf, (Arc<sourcemap::DecodedMap>, usize, u64)>,
    bytes: usize,
    // hits, misses, evictions, load failures, not found; the last parse in ms.
    counts: [u64; 5],
    parse_ms: f64,
    tick: u64,
    max_entries: usize,
    max_bytes: usize,
}
static MAPS: LazyLock<Mutex<MapCache>> = LazyLock::new(|| {
    let positive = |key: &str, default: usize| {
        env::var(key)
            .ok()
            .and_then(|v| v.parse::<usize>().ok())
            .filter(|n| *n > 0)
            .unwrap_or(default)
    };
    Mutex::new(MapCache {
        entries: HashMap::new(),
        bytes: 0,
        counts: [0; 5],
        parse_ms: 0.,
        tick: 0,
        max_entries: positive("SOURCEMAP_CACHE_MAX_ENTRIES", 200),
        max_bytes: positive("SOURCEMAP_CACHE_MAX_BYTES_MB", 500).saturating_mul(1 << 20),
    })
});
impl MapCache {
    fn get(&mut self, path: &Path) -> Option<Arc<sourcemap::DecodedMap>> {
        self.tick += 1;
        let Some(entry) = self.entries.get_mut(path) else {
            self.counts[1] += 1;
            return None;
        };
        self.counts[0] += 1;
        entry.2 = self.tick;
        Some(entry.0.clone())
    }
    fn insert(&mut self, path: PathBuf, map: Arc<sourcemap::DecodedMap>, size: usize) {
        if size > self.max_bytes {
            return;
        }
        self.remove(&path);
        self.tick += 1;
        self.bytes += size;
        self.entries.insert(path, (map, size, self.tick));
        while self.entries.len() > self.max_entries || self.bytes > self.max_bytes {
            let Some(oldest) = self
                .entries
                .iter()
                .min_by_key(|(_, e)| e.2)
                .map(|(k, _)| k.clone())
            else {
                break;
            };
            self.remove(&oldest);
            self.counts[2] += 1;
        }
    }
    fn remove(&mut self, path: &Path) {
        if let Some((_, size, _)) = self.entries.remove(path) {
            self.bytes -= size;
        }
    }
}
pub fn invalidate(file: &Path) {
    MAPS.guard().remove(file)
}
fn load_map(file: PathBuf) -> Option<Arc<sourcemap::DecodedMap>> {
    if let Some(map) = MAPS.guard().get(&file) {
        return Some(map);
    }
    let Ok(bytes) = storage::read(&file) else {
        MAPS.guard().counts[4] += 1;
        return None;
    };
    let started = std::time::Instant::now();
    let Ok(map) = sourcemap::decode_slice(&bytes) else {
        MAPS.guard().counts[3] += 1;
        return None;
    };
    let map = Arc::new(map);
    let mut cache = MAPS.guard();
    cache.parse_ms = started.elapsed().as_secs_f64() * 1000.;
    cache.insert(file, map.clone(), bytes.len());
    Some(map)
}
/// Entries, bytes, the last parse in ms, then hits, misses, evictions, load failures and
/// not-found totals, for Go's traceway.sourcemap.* metrics.
pub fn cache_stats() -> Option<(usize, usize, f64, [u64; 5])> {
    let c = MAPS.guard();
    Some((c.entries.len(), c.bytes, c.parse_ms, c.counts))
}

// SOURCEMAP_CACHE_TYPE=disk (Go's mmap-backed .tw cache) and SYMBOLICATOR_PARSER
// select Go implementations; only their memory/goja defaults exist here.
pub fn check_settings() -> anyhow::Result<()> {
    match env::var("SOURCEMAP_CACHE_TYPE")
        .unwrap_or_default()
        .as_str()
    {
        "" | "memory" => {}
        "disk" => eprintln!(
            "WARNING: SOURCEMAP_CACHE_TYPE=disk is not available in this build; source maps use the memory cache (SOURCEMAP_DISK_CACHE_PATH and SOURCEMAP_DISK_CACHE_MAX_MB are ignored)"
        ),
        other => anyhow::bail!("unknown SOURCEMAP_CACHE_TYPE: {other}"),
    }
    match env::var("SYMBOLICATOR_PARSER").unwrap_or_default().as_str() {
        "" | "goja" => Ok(()),
        // A Go server built with it runs with this set, and the same file has to start this one.
        "oxc" => {
            eprintln!(
                "WARNING: SYMBOLICATOR_PARSER=oxc is not available in this build; function names use its own parser"
            );
            Ok(())
        }
        other => anyhow::bail!(
            "symbolicator parser init failed: scopes: unknown bundle parser {other:?} (available: goja)"
        ),
    }
}
const UPLOAD_LIMIT: usize = 250 << 20;
enum Cut {
    Overflow,
    Slow,
    Broken,
}
/// The upload body as Go's parseMultipartCapped reads it: at most 250 MiB, 30 seconds idle,
/// 30 minutes in all, and no slower than 1 KB/s after 20 seconds.
async fn read_upload(body: axum::body::Body) -> Result<(Spool, Option<Cut>)> {
    use futures_util::StreamExt;
    let mut frames = body.into_data_stream();
    let start = tokio::time::Instant::now();
    let stop = start + Duration::from_secs(1800);
    let mut spool = Spool::default();
    loop {
        let deadline = (tokio::time::Instant::now() + Duration::from_secs(30)).min(stop);
        http1::set_read_deadline(Some(deadline));
        let data = match tokio::time::timeout_at(deadline, frames.next()).await {
            Err(_) => return Ok((spool, Some(Cut::Slow))),
            Ok(None) => {
                http1::set_read_deadline(None);
                return Ok((spool, None));
            }
            Ok(Some(Err(e))) if http1::timed_out(&e) => return Ok((spool, Some(Cut::Slow))),
            Ok(Some(Err(_))) => return Ok((spool, Some(Cut::Broken))),
            Ok(Some(Ok(data))) => data,
        };
        let room = UPLOAD_LIMIT - spool.len();
        if data.len() > room {
            spool.extend(&data[..room]);
            return Ok((spool, Some(Cut::Overflow)));
        }
        spool.extend(&data);
        if spool.full() {
            spool = crate::blocking(move || spool.flush().map(|_| spool))
                .await?
                .map_err(internal)?;
        }
        let elapsed = start.elapsed();
        if elapsed > Duration::from_secs(20) && (spool.len() as f64) < 1024. * elapsed.as_secs_f64()
        {
            return Ok((spool, Some(Cut::Slow)));
        }
    }
}
pub async fn upload(app: Arc<App>, req: Request, token: String) -> Result<Response> {
    if token.is_empty() {
        return Err(err(401, ""));
    }
    let lookup = app.clone();
    let project = match crate::blocking(move || -> Result<String> {
        lookup
            .read()?
            .query_row(
                "SELECT id FROM projects WHERE source_map_token=?",
                [token],
                |r| r.get(0),
            )
            .optional()?
            .ok_or(err(401, ""))
    })
    .await?
    {
        Ok(project) => project,
        Err(error) => return Err(error),
    };
    let permit = match app.upload_gate.acquire().await {
        Ok(permit) => permit,
        Err(error) => return Err(error),
    };
    let native = req.uri().path() == "/api/symbols/upload";
    let (parts, body) = req.into_parts();
    let header = |name| {
        parts
            .headers
            .get(name)
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_owned()
    };
    let content_type = header(axum::http::header::CONTENT_TYPE);
    let total = || err(413, "Total upload size exceeds 250MB");
    if header(axum::http::header::CONTENT_LENGTH)
        .parse::<u64>()
        .is_ok_and(|n| n > UPLOAD_LIMIT as u64)
    {
        return Err(total());
    }
    let reading = (!native)
        .then(|| monitoring::start_span("reading source map upload"))
        .flatten();
    let (body, cut) = read_upload(body).await?;
    let (body, parsed) = crate::blocking(move || {
        let body = body.finish()?;
        let parsed = form::parse(&content_type, &body);
        anyhow::Ok((body, parsed))
    })
    .await?
    .map_err(internal)?;
    if let Some(span) = reading {
        span.end();
    }
    let form = match (parsed, cut) {
        (Err(form::Fail::Spool(e)), _) => return Err(internal(e)),
        (Err(form::Fail::TooLarge), _) => {
            return Err(validation(
                "Too many files in one request; split the upload into smaller batches",
            ));
        }
        (Err(form::Fail::Invalid), _) | (Err(form::Fail::Short), None) => {
            return Err(err(400, "Failed to parse multipart form"));
        }
        (_, Some(Cut::Overflow)) => return Err(total()),
        (_, Some(Cut::Slow)) => return Err(err(408, "Request body arrived too slowly")),
        (_, Some(Cut::Broken)) => return Err(err(400, "Failed to parse multipart form")),
        (Ok(form), None) => form,
    };
    let symbols = dwarf::Upload {
        arch: form.value("arch"),
        debug_id: form.value("debug_id"),
        build: form.value("proguard_uuid"),
    };
    let base = directory(&project);
    let files: Vec<(String, form::Data)> = form
        .files
        .into_iter()
        .filter(|(name, ..)| name == "files")
        .map(|(_, file, data)| (file, data))
        .collect();
    if files.is_empty() {
        return Err(err(400, "No files uploaded"));
    }
    let count = files.len().to_string();
    let files: Vec<(String, form::Data)> = if native {
        files
    } else {
        let accepted: Vec<_> = files
            .into_iter()
            .filter(|(file, _)| {
                matches!(
                    file.rsplit_once('.').map(|p| p.1),
                    Some("map" | "js" | "cjs" | "mjs")
                )
            })
            .collect();
        if let Some((file, _)) = accepted.iter().find(|(_, d)| d.of(&body).len() > 50 << 20) {
            return Err(err(400, &format!("File {file} exceeds 50MB limit")));
        }
        accepted
    };
    crate::blocking(move || {
        let _permit = permit;
        // Go's spans of a source map upload (the native symbol upload has none).
        let _storing = (!native).then(|| {
            let span = monitoring::span("storing source map upload");
            monitoring::attr("upload.file_count", &count);
            monitoring::attr("upload.store_concurrency", "8");
            span
        });
        let mut stale = BTreeSet::new();
        let mut store = |name: &str, path: &Path, bytes: &[u8]| -> Result<()> {
            monitoring::spanned(name, &[("upload.bytes", &bytes.len().to_string())], || {
                storage::write(path, bytes).map_err(internal)
            })?;
            monitoring::spanned("sourcemap.invalidate_cache", &[], || invalidate(path));
            stale.insert(index(path));
            Ok(())
        };
        let mut stored = || -> Result<usize> {
            let mut uploaded = 0;
            for (file, data) in &files {
                let bytes = data.of(&body);
                if native {
                    uploaded += usize::from(symbols.store(&project, file, bytes)?);
                    continue;
                }
                uploaded += 1;
                monitoring::spanned(
                    "sourcemap.read_file",
                    &[("upload.bytes", &bytes.len().to_string())],
                    || (),
                );
                store("sourcemap.write_file", &base.join(file), bytes)?;
                if let Some(id) =
                    monitoring::spanned("sourcemap.extract_debug_id", &[], || debug_id(file, bytes))
                {
                    let suffix = if file.ends_with(".map") {
                        "js.map"
                    } else {
                        "js"
                    };
                    store(
                        "sourcemap.write_debug_id_alias",
                        &base.join("by-debug-id").join(format!("{id}.{suffix}")),
                        bytes,
                    )?;
                }
            }
            Ok(uploaded)
        };
        let uploaded = stored();
        stale.iter().for_each(|index| drop_index(index));
        Ok(Json(json!({"uploaded":uploaded?})).into_response())
    })
    .await?
}
/// The lines of a file that may be large and binary, read without a copy of the whole.
fn lines(bytes: &[u8]) -> impl Iterator<Item = std::borrow::Cow<'_, str>> {
    bytes
        .split(|b| *b == b'\n')
        .map(|line| String::from_utf8_lossy(line.strip_suffix(b"\r").unwrap_or(line)))
}
impl dwarf::Upload {
    /// Stores one native symbol file; false for a file of no kind this server reads.
    fn store(&self, project: &str, file: &str, bytes: &[u8]) -> Result<bool> {
        if bytes.len() > 200 << 20 {
            return Err(err(400, &format!("File {file} exceeds 200MB limit")));
        }
        if dwarf::macho(bytes) {
            dwarf::ios(project, file, bytes)?;
            return Ok(true);
        }
        let mapping_file = lines(&bytes[..bytes.len().min(65536)])
            .take(401)
            .any(|l| l.starts_with("# compiler: R8") || class_line(&l));
        if !mapping_file {
            if file.ends_with(".symbols") {
                self.dart(project, file, bytes)?;
                return Ok(true);
            }
            return Ok(false);
        }
        let build = &self.build;
        if build.is_empty() {
            return Err(err(
                400,
                &format!(
                    "no proguard_uuid for {file}; pass a 'proguard_uuid' field (the build UUID)"
                ),
            ));
        }
        let path = mapping(project, build)
            .ok_or_else(|| validation(&format!("invalid proguard_uuid {build:?} for {file}")))?;
        if !lines(bytes).any(|l| class_line(&l)) {
            return Err(validation(&format!(
                "{file} is not a valid R8/ProGuard mapping"
            )));
        }
        write(&path, bytes)?;
        Ok(true)
    }
}

pub fn ids(kvs: &[KeyValue]) -> Option<Ids> {
    let data = kvs
        .iter()
        .find(|kv| kv.key == "traceway.debug_ids")?
        .value
        .as_ref()?;
    crate::go_json::from_str(&ingest::text(data)).ok()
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
                let map = maps
                    .entry(candidate.clone())
                    .or_insert_with(|| load_map(base.join(candidate)));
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

#[cfg(test)]
mod cache_tests {
    use super::*;

    #[test]
    fn map_cache_evicts_least_recently_used_within_limits() {
        let map = Arc::new(
            sourcemap::decode_slice(br#"{"version":3,"sources":[],"names":[],"mappings":""}"#)
                .unwrap(),
        );
        let mut cache = MapCache {
            entries: HashMap::new(),
            bytes: 0,
            counts: [0; 5],
            parse_ms: 0.,
            tick: 0,
            max_entries: 2,
            max_bytes: 100,
        };
        cache.insert("a".into(), map.clone(), 10);
        cache.insert("b".into(), map.clone(), 10);
        assert!(cache.get(Path::new("a")).is_some());
        cache.insert("c".into(), map.clone(), 10);
        assert!(cache.get(Path::new("b")).is_none());
        assert!(cache.get(Path::new("a")).is_some());
        cache.insert("d".into(), map.clone(), 85);
        assert!(cache.get(Path::new("c")).is_none());
        assert_eq!(cache.bytes, 95);
        cache.insert("huge".into(), map.clone(), 101);
        assert!(cache.get(Path::new("huge")).is_none());
        cache.remove(Path::new("d"));
        cache.remove(Path::new("a"));
        assert_eq!((cache.entries.len(), cache.bytes), (0, 0));
    }
}
