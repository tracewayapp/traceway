//! `/api/sourcemaps/upload` and `/api/symbols/upload`: a form of files, sent by a build with its
//! project's source map token.

use std::{
    collections::BTreeSet,
    sync::{Arc, LazyLock},
};

use axum::{
    Json, Router,
    body::Body,
    extract::State,
    http::{HeaderMap, header},
    routing::post,
};
use regex::Regex;
use rusqlite::OptionalExtension;
use serde::{Deserialize, Serialize};

use crate::symbols::{
    debug_files::{self, Fields},
    form::{Fail, File, Form},
    index, invalidate, javascript, replaced,
    spool::{self, Spool},
};
use crate::{
    app::App,
    error::{Error, Result, err, internal, validation},
    middleware::{
        body::{Pace, Parts},
        extract::{bearer, text},
    },
    monitoring,
    scope::blocking,
    storage,
};

const TOTAL_LIMIT: usize = 250 << 20;
const SOURCE_MAP_LIMIT: usize = 50 << 20;

#[derive(Serialize)]
struct Uploaded {
    uploaded: usize,
}

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route("/api/sourcemaps/upload", post(source_maps))
        .route("/api/symbols/upload", post(symbols))
}

/// A form that was read whole, and the body its files are in.
struct Upload {
    form: Form,
    body: spool::Body,
}

async fn source_maps(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    body: Body,
) -> Result<Json<Uploaded>> {
    let project = project(&app, &headers).await?;
    let permit = app.upload_gate.acquire().await?;
    let reading = monitoring::start_span("reading source map upload");
    let received = receive(&headers, body).await;
    if let Some(reading) = reading {
        reading.end();
    }
    let Upload { form, body } = received?;
    let files = files(form)?;
    let sent = files.len();
    let files: Vec<File> = files.into_iter().filter(is_source_map).collect();
    if let Some(file) = files.iter().find(|f| f.data.len() > SOURCE_MAP_LIMIT) {
        let message = format!("File {} exceeds 50MB limit", file.name);
        return Err(err(400, &message));
    }
    blocking(move || {
        let _permit = permit;
        let _storing = monitoring::span("storing source map upload");
        monitoring::attr("upload.file_count", &sent.to_string());
        monitoring::attr("upload.store_concurrency", "8");
        let mut stale = BTreeSet::new();
        let stored = files
            .iter()
            .try_for_each(|file| store(&project, file, &body, &mut stale));
        // Once more with every file in place, whatever became of the rest: a map and its bundle
        // share an index, which may have been built between the two.
        stale.iter().for_each(|index| replaced(index));
        stored?;
        let uploaded = files.len();
        Ok(Json(Uploaded { uploaded }))
    })
    .await?
}

async fn symbols(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    body: Body,
) -> Result<Json<Uploaded>> {
    let project = project(&app, &headers).await?;
    let permit = app.upload_gate.acquire().await?;
    let Upload { form, body } = receive(&headers, body).await?;
    let fields = Fields {
        arch: form.text("arch").to_owned(),
        debug_id: form.text("debug_id").to_owned(),
        proguard_uuid: form.text("proguard_uuid").to_owned(),
    };
    let files = files(form)?;
    blocking(move || {
        let _permit = permit;
        let mut uploaded = 0;
        for File { name, data } in files {
            uploaded += usize::from(debug_files::store(&project, &fields, &name, &body[data])?);
        }
        Ok(Json(Uploaded { uploaded }))
    })
    .await?
}

/// The project whose source map token the request carries.
async fn project(app: &Arc<App>, headers: &HeaderMap) -> Result<String> {
    let token = bearer(headers).to_owned();
    if token.is_empty() {
        return Err(err(401, ""));
    }
    let app = app.clone();
    blocking(move || {
        app.read()?
            .query_row(
                "SELECT id FROM projects WHERE source_map_token=?",
                [token],
                |row| row.get(0),
            )
            .optional()?
            .ok_or(err(401, ""))
    })
    .await?
}

async fn receive(headers: &HeaderMap, body: Body) -> Result<Upload> {
    let declared = text(headers, header::CONTENT_LENGTH).parse::<usize>();
    if declared.is_ok_and(|length| length > TOTAL_LIMIT) {
        return Err(too_large());
    }
    let mut spool = Spool::default();
    let mut parts = Parts::new(body, Pace::UPLOAD);
    while let Some(part) = parts.next().await? {
        if spool.len() + part.len() > TOTAL_LIMIT {
            return Err(too_large());
        }
        spool.extend(&part);
        if spool.full() {
            spool = blocking(move || spool.flush().map(|()| spool))
                .await?
                .map_err(internal)?;
        }
    }
    let content_type = text(headers, header::CONTENT_TYPE).to_owned();
    blocking(move || {
        let body = spool.finish().map_err(internal)?;
        let form = Form::parse(&content_type, &body).map_err(|fail| match fail {
            Fail::TooManyParts => {
                validation("Too many files in one request; split the upload into smaller batches")
            }
            Fail::Malformed => err(400, "Failed to parse multipart form"),
        })?;
        Ok(Upload { form, body })
    })
    .await?
}

fn too_large() -> Error {
    err(413, "Total upload size exceeds 250MB")
}

fn files(form: Form) -> Result<Vec<File>> {
    let files = form.into_files("files");
    if files.is_empty() {
        return Err(err(400, "No files uploaded"));
    }
    Ok(files)
}

fn is_source_map(file: &File) -> bool {
    let extension = file.name.rsplit_once('.').map(|(_, extension)| extension);
    matches!(extension, Some("map" | "js" | "cjs" | "mjs"))
}

/// Stores a map or a bundle under its name and, when it carries one, under its debug id.
fn store(project: &str, file: &File, body: &[u8], stale: &mut BTreeSet<String>) -> Result<()> {
    let bytes = &body[file.data.clone()];
    let size = bytes.len().to_string();
    let mut write = |span: &str, path: String| -> Result<()> {
        monitoring::spanned(span, &[("upload.bytes", &size)], || {
            storage::write(&path, bytes).map_err(internal)
        })?;
        monitoring::spanned("sourcemap.invalidate_cache", &[], || invalidate(&path));
        stale.insert(index(&path));
        Ok(())
    };
    monitoring::spanned("sourcemap.read_file", &[("upload.bytes", &size)], || ());
    write(
        "sourcemap.write_file",
        format!("sourcemaps/{project}/{}", file.name),
    )?;
    let id = monitoring::spanned("sourcemap.extract_debug_id", &[], || {
        debug_id(&file.name, bytes)
    });
    if let Some(id) = id {
        let extension = if file.name.ends_with(".map") {
            "js.map"
        } else {
            "js"
        };
        write(
            "sourcemap.write_debug_id_alias",
            format!("sourcemaps/{project}/by-debug-id/{id}.{extension}"),
        )?;
    }
    Ok(())
}

/// The debug id (ECMA-426) a bundler wrote into a map or a bundle.
fn debug_id(file: &str, bytes: &[u8]) -> Option<String> {
    if file.ends_with(".map") {
        #[derive(Deserialize)]
        struct Ids {
            #[serde(rename = "debugId")]
            standard: Option<String>,
            debug_id: Option<String>,
        }
        let ids: Ids = serde_json::from_slice(bytes).ok()?;
        return [ids.standard, ids.debug_id]
            .into_iter()
            .flatten()
            .find_map(|id| javascript::debug_id(&id));
    }
    static MARKER: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"//[#@] debugId=([0-9a-fA-F-]{36})").unwrap());
    let tail = String::from_utf8_lossy(&bytes[bytes.len().saturating_sub(4096)..]);
    // A bundle can carry the comments of the bundles it was built from; its own comes last.
    javascript::debug_id(&MARKER.captures_iter(&tail).last()?[1])
}
