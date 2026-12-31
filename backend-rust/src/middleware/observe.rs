//! What the server records about the requests it answers.

use std::{net::SocketAddr, panic::AssertUnwindSafe, sync::Arc, time::Instant};

use axum::{
    extract::{ConnectInfo, Request, State},
    http::StatusCode,
    middleware::Next,
    response::{IntoResponse, Response},
};
use futures_util::FutureExt;

use super::{endpoint::route_of, extract::ClientIp};
use crate::scope::Scope;
use crate::{app::App, error::Error, monitoring};

/// Answers a request within its scope and span. A handler that panics answers 500, and the panic
/// hook has reported it by then.
pub async fn observe(State(app): State<Arc<App>>, mut request: Request, next: Next) -> Response {
    let peer = request
        .extensions()
        .get::<ConnectInfo<SocketAddr>>()
        .map_or(SocketAddr::from(([127, 0, 0, 1], 0)), |peer| peer.0);
    let client = app
        .proxies
        .client(peer.ip().to_canonical(), request.headers());
    request.extensions_mut().insert(ClientIp(client));
    let span = app
        .reporter
        .as_ref()
        .and_then(|reporter| reporter.request(&request, peer, client));
    let method = request.method().clone();
    // The pattern and not the path, which can carry a token.
    let route = route_of(&request);
    let started = Instant::now();
    let answer = monitoring::scoped(span.clone(), next.run(request));
    let mut response = AssertUnwindSafe(Scope::default().run(answer))
        .catch_unwind()
        .await
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
    let status = response.status();
    if let Some(reporter) = &app.reporter {
        if let Some(route) = &route
            && monitoring::INGEST_ROUTES.contains(&route.as_str())
        {
            monitoring::ingest_outcome(route, status.as_u16(), started.elapsed());
        }
        if let Some(span) = span {
            response = reporter.record(span, response);
        }
    }
    if status.is_server_error()
        && let Some(error) = response.extensions().get::<Error>()
    {
        monitoring::log_local(&format!(
            "ERROR: {method} {} answered {} after {} ms: {error}",
            route.as_deref().unwrap_or("an unknown path"),
            status.as_u16(),
            started.elapsed().as_millis()
        ));
    }
    response
}
