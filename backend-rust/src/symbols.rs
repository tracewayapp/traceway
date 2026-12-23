use super::*;
mod cache;
mod debug;
pub mod dwarf;
mod dwarf_check;
mod elf;
mod flat;
mod form;
mod jsstack;
mod macho;
mod mapfile;
mod r8;
mod scopes;
mod spool;
pub use cache::stats;
use cache::{Artifact, Fail};
pub use jsstack::canonicalize;
use opentelemetry_proto::tonic::common::v1::KeyValue;
use regex::Regex;
use spool::Spool;
use std::{
    collections::{BTreeMap, BTreeSet},
    sync::LazyLock,
};

type Ids = BTreeMap<String, String>;
fn normalize(s: &str) -> Option<String> {
    let s = s.trim();
    let id = Uuid::parse_str(s).ok()?.to_string();
    id.eq_ignore_ascii_case(s).then_some(id)
}
fn debug_id(file: &str, bytes: &[u8]) -> Option<String> {
    if file.ends_with(".map") {
        #[derive(Deserialize)]
        struct Ids {
            #[serde(default, rename = "debugId")]
            id: Option<String>,
            #[serde(default)]
            debug_id: Option<String>,
        }
        let ids: Ids = crate::go_json::from_slice(bytes).ok()?;
        return [ids.id, ids.debug_id]
            .into_iter()
            .flatten()
            .find_map(|id| normalize(&id));
    }
    static MARKER: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"//[#@] debugId=([0-9a-fA-F-]{36})").unwrap());
    let tail = String::from_utf8_lossy(&bytes[bytes.len().saturating_sub(4096)..]);
    // A bundle can carry the comments of the bundles it was built from; its own comes last.
    normalize(&MARKER.captures_iter(&tail).last()?[1])
}
fn write(file: &str, bytes: &[u8]) -> Result<()> {
    storage::write(file, bytes).map_err(internal)?;
    replaced(&index(file));
    Ok(())
}
/// Where either server keeps the index it compiles from an uploaded file.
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
    if let Err(e) = storage::delete(index) {
        monitoring::capture_error(&format!("deleting the stale index {index}"), &e.to_string())
    }
    cache::drop_from_disk(index);
    cache::invalidate(index)
}
pub fn invalidate(file: &str) {
    cache::invalidate(&index(file))
}

// SOURCEMAP_CACHE_TYPE=disk (Go's mmap-backed .tw cache) and SYMBOLICATOR_PARSER select Go
// implementations. This build has the memory cache, and one parser that names what both of Go's do.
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
        "" | "scan" | "goja" | "oxc" => Ok(()),
        other => anyhow::bail!(
            "symbolicator parser init failed: scopes: unknown bundle parser {other:?} (available: oxc, scan)"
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
    let base = format!("sourcemaps/{project}");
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
        let mut store = |name: &str, path: &str, bytes: &[u8]| -> Result<()> {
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
                store("sourcemap.write_file", &format!("{base}/{file}"), bytes)?;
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
                        &format!("{base}/by-debug-id/{id}.{suffix}"),
                        bytes,
                    )?;
                }
            }
            Ok(uploaded)
        };
        let uploaded = stored();
        stale.iter().for_each(|index| replaced(index));
        Ok(Json(json!({"uploaded":uploaded?})).into_response())
    })
    .await?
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
        if !r8::looks_like(bytes) {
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
        if r8::Mapping::parse(bytes.to_vec()).is_empty() {
            return Err(validation(&format!(
                "{file} is not a valid R8/ProGuard mapping"
            )));
        }
        write(&path, bytes)?;
        Ok(true)
    }
}

/// The debug ids of a stack's bundles, from the first of these to carry any.
pub fn ids(sets: &[&[KeyValue]]) -> Option<Ids> {
    let raw = sets
        .iter()
        .map(|kvs| ingest::string_attr(kvs, "traceway.debug_ids"))
        .find(|s| !s.is_empty())
        .filter(|s| s.len() <= 64 << 10)?;
    crate::go_json::from_str(raw)
        .ok()
        .filter(|ids: &Ids| ids.len() <= 500)
}

pub fn js(language: &str, scope: &str) -> bool {
    matches!(
        language.to_lowercase().as_str(),
        "webjs" | "nodejs" | "javascript" | "typescript"
    ) || scope == "next.js"
        || scope.starts_with('@') && scope.contains('/')
}

fn map_index(map: &str, bundle: &str) -> Option<Arc<Artifact>> {
    cache::index(&index(map), mapfile::valid, || {
        let map = cache::read(map)?;
        let bundle = match cache::read(bundle) {
            Err(Fail::Missing) => vec![],
            other => other?,
        };
        mapfile::build(&map, &bundle).map_err(Fail::Broken)
    })
}
/// A canonical JavaScript stack with the location, and the function before it, of each frame a
/// map of the project covers.
pub fn resolve(project: &str, stack: &str, ids: Option<&Ids>) -> String {
    static FRAME: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"^([\t\n\f\r ]{4})(.+):([0-9]+):([0-9]+)$").unwrap());
    let directory = format!("sourcemaps/{project}");
    let mut maps: HashMap<String, Option<Arc<Artifact>>> = HashMap::new();
    let mut output: Vec<String> = vec![];
    let mut resolved = 0;
    for line in stack.split('\n') {
        let place = FRAME
            .captures(line)
            .filter(|_| resolved < 50)
            .and_then(|c| {
                let path = c.get(2)?.as_str();
                let name = dwarf::base(path.split(['?', '#']).next()?);
                let id = ids.and_then(|ids| {
                    let id = |key| normalize(ids.get(key)?);
                    id(path).or_else(|| id(name))
                });
                let mut find = |bundle: String| {
                    maps.entry(bundle)
                        .or_insert_with_key(|bundle| map_index(&format!("{bundle}.map"), bundle))
                        .clone()
                };
                let map = id
                    .and_then(|id| find(format!("{directory}/by-debug-id/{id}.js")))
                    .or_else(|| find(format!("{directory}/{name}")))?;
                let position = |i: usize| {
                    let n = c[i].parse::<i64>().unwrap_or(i64::MAX);
                    n.wrapping_sub(1) as u32
                };
                let place = mapfile::lookup(map.index(), position(3), position(4))?;
                Some((c.get(1)?.as_str(), place))
            });
        let Some((indent, place)) = place else {
            output.push(line.to_owned());
            continue;
        };
        resolved += 1;
        if !place.function.is_empty()
            && let Some(caller) = output.last_mut()
            && caller.trim().ends_with("()")
        {
            let indent = caller.len() - caller.trim().len();
            *caller = format!(
                "{}{}()",
                caller.get(..indent).unwrap_or_default(),
                place.function
            )
        }
        let file = Some(place.file).filter(|f| !f.is_empty());
        output.push(format!(
            "{indent}{}:{}:{}",
            file.as_deref().unwrap_or("<unknown>"),
            place.line,
            place.col
        ))
    }
    output.join("\n")
}
/// The stack inside a replay's error log line, or the line as it is when no frame of it resolves.
pub fn recording(project: &str, text: &str, ids: Option<&Ids>) -> String {
    let canonical = canonicalize(text);
    let resolved = resolve(project, &canonical, ids);
    if canonical == text || resolved == canonical {
        return text.to_owned();
    }
    resolved
}

fn mapping(project: &str, build: &str) -> Option<String> {
    let id: String = build
        .chars()
        .filter(|c| c.is_ascii_hexdigit() || *c == '-')
        .collect();
    (!id.is_empty()).then(|| format!("androidmappings/{project}/{id}.txt"))
}
pub fn android(project: &str, build: &str, stack: &str) -> String {
    if !r8::is_trace(stack) {
        return stack.into();
    }
    let found = mapping(project, build).and_then(|file| {
        cache::get(&index(&file), |_| {
            Ok(Artifact::Mapping(r8::Mapping::parse(cache::read(&file)?)))
        })
    });
    let Some(Artifact::Mapping(mapping)) = found.as_deref() else {
        return stack.into();
    };
    let result = mapping.retrace(stack);
    let result = result.trim_end_matches('\n');
    if result.is_empty() || result == stack.trim_end_matches('\n') {
        return stack.into();
    }
    result.into()
}

#[cfg(test)]
mod index_tests {
    use super::*;
    use sha2::{Digest, Sha256};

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
