//! One session: its page, its recording, and the triggers sessions are recorded for.

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use super::{
    Activity, Reason, Shown, TABLE, Time, days_around, list,
    playback::{Playback, playback},
};
use crate::{
    account::Project,
    app::App,
    error::{Result, err},
    http::extract::{Query, Raw},
    monitoring, stamp, telemetry,
};

/// A stored piece of a recording.
struct Segment {
    path: String,
    activity: Activity,
}

struct Found {
    session: Shown,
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

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Exception {
    id: String,
    exception_hash: String,
    stack_trace: String,
    recorded_at: Time,
    is_message: bool,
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
    let _failing = monitoring::error_context("error loading session exceptions");
    list::attach_reasons(&db, &project.id, std::slice::from_mut(&mut session))?;
    let [from, to] = days_around(session.started_at, session.started_at)?;
    let exceptions = telemetry::collect(
        &db,
        "SELECT id,exception_hash,stack_trace,recorded_at,is_message FROM exceptions_v2
        WHERE project_id=? AND session_id=? AND recorded_at BETWEEN ? AND ? AND recorded_at<=?
        ORDER BY recorded_at",
        [&project.id, &id, &from, &to, &stamp(cutoff)],
        |row| {
            Ok(Exception {
                id: row.get(0)?,
                exception_hash: row.get(1)?,
                stack_trace: row.get(2)?,
                recorded_at: telemetry::time(row.get(3)?)?,
                is_message: row.get(4)?,
            })
        },
    )?;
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
    let reasons = telemetry::collect(
        &*app.view(None)?,
        "SELECT trigger_id,name,sequence,revision,MAX(fired_at) FROM session_recording_reasons
        WHERE project_id=? GROUP BY trigger_id,name,sequence,revision
        ORDER BY MAX(fired_at) DESC LIMIT 200",
        [&project.id],
        Reason::read,
    )?;
    Ok(Json(json!({"reasons": reasons})))
}

fn find(db: &telemetry::Connection, project: &str, id: &str, started_at: &str) -> Result<Found> {
    let _loading = monitoring::span("loading session");
    let _failing = monitoring::error_context("error loading session");
    let hinted = match started_at.parse() {
        Ok(at) => newest(db, project, id, Some(at))?,
        Err(_) => None,
    };
    let mut session = match hinted {
        Some(session) => session,
        None => newest(db, project, id, None)?.ok_or_else(|| err(404, "Session not found"))?,
    };
    let segments = segments(db, project, &session)?;
    let recorded: Vec<_> = segments.iter().map(|segment| segment.activity).collect();
    let cutoff = session.settle(&recorded);
    Ok(Found {
        session,
        segments,
        cutoff,
    })
}

/// The last session under `id`, or the last that started within a day of `around`.
fn newest(
    db: &telemetry::Connection,
    project: &str,
    id: &str,
    around: Option<Time>,
) -> Result<Option<Shown>> {
    let mut args = vec![project.to_owned(), id.to_owned()];
    let mut bounds = "";
    if let Some(at) = around {
        args.extend(days_around(at, at)?);
        bounds = "AND started_at BETWEEN ? AND ?";
    }
    let sql = format!(
        "SELECT * FROM {TABLE} WHERE project_id=? AND id=? {bounds} ORDER BY started_at DESC LIMIT 1"
    );
    Ok(telemetry::collect(db, &sql, args, Shown::read)?.pop())
}

fn segments(db: &telemetry::Connection, project: &str, session: &Shown) -> Result<Vec<Segment>> {
    let [from, to] = days_around(session.started_at, session.started_at)?;
    let mut segments = telemetry::collect(
        db,
        "SELECT file_path,recorded_at,ended_at FROM session_recordings
        WHERE project_id=? AND session_id=? AND recorded_at BETWEEN ? AND ?
        ORDER BY segment_index,recorded_at DESC",
        [project, &session.id, &from, &to],
        |row| {
            Ok(Segment {
                path: row.get("file_path")?,
                activity: Activity::read(row)?,
            })
        },
    )?;
    // A retried upload stores the same file twice.
    let mut seen = HashSet::new();
    segments.retain(|segment| seen.insert(segment.path.clone()));
    Ok(segments)
}
