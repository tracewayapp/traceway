//! One session: its page, its recording, and the triggers sessions are recorded for.

use std::sync::Arc;

use axum::{
    Json,
    extract::{Path, State},
};
use serde::Deserialize;
use serde_json::{Value, json};
use uuid::Uuid;

use super::Time;
use crate::{
    app::App,
    db::telemetry,
    error::{Result, err},
    middleware::extract::{Query, Raw},
    models::{
        project::Project,
        session::{Segment, Session},
        session_recording::Playback,
    },
    monitoring,
    repositories::telemetry::{session_recording_reasons, session_recordings, sessions},
    services::recordings::playback,
};

struct Found {
    session: Session,
    segments: Vec<Segment>,
    /// What came later under the session's id belongs to no session.
    cutoff: Time,
}

/// When the caller believes the session started, which makes it quicker to find.
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Hint {
    started_at: String,
}

pub(super) fn read(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<Uuid>,
    Raw(body): Raw,
) -> Result<Json<Value>> {
    let hint: Hint = serde_json::from_slice(&body).unwrap_or_default();
    let db = app.view(None)?;
    let id = id.to_string();
    let Found {
        mut session,
        cutoff,
        ..
    } = find(&db, &project.id, &id, &hint.started_at)?;
    let _loading = monitoring::span("loading session exceptions");
    session_recording_reasons::attach(&db, &project.id, std::slice::from_mut(&mut session))?;
    let exceptions = sessions::exceptions(&db, &project.id, &id, session.started_at, cutoff)?;
    Ok(Json(json!({"session": session, "exceptions": exceptions})))
}

pub(super) fn recording(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<Uuid>,
    query: Query,
) -> Result<Json<Playback>> {
    let found = find(
        &*app.view(None)?,
        &project.id,
        &id.to_string(),
        query.text("startedAt"),
    )?;
    let files = monitoring::spanned("loading session segments", &[], || {
        found
            .segments
            .into_iter()
            .filter(|segment| segment.activity.at <= found.cutoff)
            .map(|segment| segment.path)
            .collect()
    });
    let playback = monitoring::spanned("reading session segments", &[], || {
        playback(&project.id, files, true)
    });
    Ok(Json(playback))
}

pub(super) fn recording_reasons(
    State(app): State<Arc<App>>,
    project: Project,
) -> Result<Json<Value>> {
    let reasons = session_recording_reasons::latest(&*app.view(None)?, &project.id)?;
    Ok(Json(json!({"reasons": reasons})))
}

fn find(db: &telemetry::Connection, project: &str, id: &str, started_at: &str) -> Result<Found> {
    let _loading = monitoring::span("loading session");
    let hinted = match started_at.parse() {
        Ok(at) => sessions::newest(db, project, id, Some(at))?,
        Err(_) => None,
    };
    let mut session = match hinted {
        Some(session) => session,
        None => {
            sessions::newest(db, project, id, None)?.ok_or_else(|| err(404, "Session not found"))?
        }
    };
    let segments = session_recordings::of_session(db, project, &session)?;
    let recorded: Vec<_> = segments.iter().map(|segment| segment.activity).collect();
    let cutoff = session.settle(&recorded);
    Ok(Found {
        session,
        segments,
        cutoff,
    })
}
