//! The deep health report, for whoever operates this server.

use std::{env, sync::Arc};

use axum::{Json, extract::State, http::HeaderMap, http::StatusCode};
use serde_json::Value;
use subtle::ConstantTimeEq;

use crate::{
    app::App,
    error::{Result, err},
    middleware::extract::bearer,
    monitoring::health,
};

pub(super) fn read(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
) -> Result<(StatusCode, Json<Value>)> {
    let secret = env::var("HEALTH_DEEP_TOKEN").unwrap_or_default();
    if secret.is_empty() {
        let message = "The deep health endpoint is disabled: set HEALTH_DEEP_TOKEN";
        return Err(err(401, message));
    }
    if !bool::from(bearer(&headers).as_bytes().ct_eq(secret.as_bytes())) {
        return Err(err(401, "Invalid health token"));
    }
    let report = health::snapshot(&app)?;
    let status = if health::is_store_down(&report) {
        StatusCode::SERVICE_UNAVAILABLE
    } else {
        StatusCode::OK
    };
    Ok((status, Json(report)))
}
