//! AI traces: one row per call of a model, and what they add up to by name, conversation and user.

mod calls;
mod conversations;
mod users;

use std::sync::Arc;

use axum::{Router, routing::post};
use serde::{Deserialize, Serialize};

use crate::{
    app::App,
    json::from_client,
    middleware::endpoint::{Role::Project, allow},
    models::ai_trace::Call,
    storage,
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/ai-traces/grouped",
            post(allow(Project, calls::grouped).agents_read()),
        )
        .route(
            "/api/ai-traces/trace",
            post(allow(Project, calls::list).agents_read()),
        )
        .route(
            "/api/ai-traces/{traceId}",
            post(allow(Project, calls::read).agents_read()),
        )
        .route(
            "/api/ai-conversations/grouped",
            post(allow(Project, conversations::grouped).agents_read()),
        )
        .route(
            "/api/ai-conversations/conversation",
            post(allow(Project, conversations::read).agents_read()),
        )
        .route(
            "/api/ai-users/grouped",
            post(allow(Project, users::grouped).agents_read()),
        )
}

#[derive(Default, Deserialize, Serialize)]
#[serde(default)]
struct Payload {
    input: String,
    output: String,
}

/// The prompt and the completion, which are kept outside the database.
fn payload(call: &Call) -> Option<Payload> {
    if call.storage_key.is_empty() {
        return None;
    }
    from_client(&storage::read(&call.storage_key).ok()?).ok()
}
