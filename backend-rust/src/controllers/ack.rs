//! The link in a notification, with which its recipient acknowledges the page without signing in.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::get,
};
use rusqlite::OptionalExtension;
use serde_json::{Value, json};

use super::pages::{Page, acknowledged, missing, users};
use crate::{
    Connection,
    app::App,
    error::Result,
    middleware::{auth, endpoint::public},
};

pub fn routes() -> Router<Arc<App>> {
    Router::new().route(
        "/api/ack/{token}",
        get(public(show).per_ip(30)).post(public(acknowledge).per_ip(10).body_limit(64 << 10)),
    )
}

/// The page a link was sent for, until it is resolved.
struct Linked {
    page: Page,
    recipient: Option<i64>,
}

impl Linked {
    fn find(db: &Connection, token: &str) -> Result<Self> {
        if !token.starts_with("twk_") {
            return Err(missing());
        }
        db.query_row(
            "SELECT p.*,n.user_id AS recipient,pr.name AS project_name FROM pages p
            JOIN page_notifications n ON n.page_id=p.id JOIN projects pr ON pr.id=p.project_id
            WHERE n.ack_token_hash=? AND p.status<>'resolved'",
            [auth::hash(token)],
            |row| {
                let mut page = Page::read(row)?;
                page.project_name = row.get("project_name")?;
                let recipient = row.get("recipient")?;
                Ok(Self { page, recipient })
            },
        )
        .optional()?
        .ok_or_else(missing)
    }
}

/// Mail scanners open every link, so looking at one changes nothing.
fn show(State(app): State<Arc<App>>, Path(token): Path<String>) -> Result<Json<Value>> {
    let db = app.read()?;
    let Linked { page, .. } = Linked::find(&db, &token)?;
    let users = users(&db, page.organization_id)?;
    let by = page.acknowledged_by.and_then(|user| users.get(&user));
    Ok(Json(json!({
        "subject": page.subject,
        "body": page.body,
        "severity": page.severity,
        "urgency": page.urgency,
        "status": page.status,
        "ruleName": page.rule_name,
        "projectName": page.project_name,
        "eventCount": page.event_count,
        "lastEventAt": page.last_event_at,
        "createdAt": page.created_at,
        "acknowledgedAt": page.acknowledged_at,
        "acknowledgedByName": by,
    })))
}

fn acknowledge(State(app): State<Arc<App>>, Path(token): Path<String>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let Linked { page, recipient } = Linked::find(&tx, &token)?;
    let first = acknowledged(&tx, page.id, recipient, "link")?;
    tx.commit()?;
    Ok(Json(if first {
        json!({"status": "acknowledged", "acknowledgedBy": recipient})
    } else {
        json!({"status": "acknowledged"})
    }))
}
