//! The link in a notification, with which its recipient acknowledges the page without signing in.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::get,
};
use serde_json::{Value, json};

use super::pages::missing;
use crate::{
    Connection,
    app::App,
    error::Result,
    middleware::endpoint::public,
    models::oncall_page::Page,
    oncall,
    repositories::transactional::{organizations, pages},
    services::credentials,
};

pub fn routes() -> Router<Arc<App>> {
    Router::new().route(
        "/api/ack/{token}",
        get(public(show).per_ip(30)).post(public(acknowledge).per_ip(10).body_limit(64 << 10)),
    )
}

/// The page a link was sent for, until it is resolved, and who got the link.
fn linked(db: &Connection, token: &str) -> Result<(Page, Option<i64>)> {
    if !token.starts_with("twk_") {
        return Err(missing());
    }
    pages::linked(db, &credentials::hash(token))?.ok_or_else(missing)
}

/// Mail scanners open every link, so looking at one changes nothing.
fn show(State(app): State<Arc<App>>, Path(token): Path<String>) -> Result<Json<Value>> {
    let db = app.read()?;
    let (page, _) = linked(&db, &token)?;
    let users = organizations::member_names(&db, page.organization_id)?;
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
    let (page, recipient) = linked(&tx, &token)?;
    let first = oncall::acknowledge(&tx, page.id, recipient, "link")?;
    tx.commit()?;
    Ok(Json(if first {
        json!({"status": "acknowledged", "acknowledgedBy": recipient})
    } else {
        json!({"status": "acknowledged"})
    }))
}
