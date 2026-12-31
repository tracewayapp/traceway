//! Requests for a method that a path is not served with.

use std::sync::Arc;

use axum::{
    extract::{Request, State},
    response::Response,
};

use crate::{
    app::App,
    error::{Result, err},
    ext,
    middleware::extract::ClientIp,
};

/// The application around this server may answer a path of ours for a method we do not.
pub async fn wrong_method(
    State(app): State<Arc<App>>,
    client: ClientIp,
    request: Request,
) -> Result<Response> {
    match ext::handle_route(app, client.0, request).await {
        Err(missing) if missing.status() == 404 => Err(err(405, "Method not allowed")),
        answer => answer,
    }
}
