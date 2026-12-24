//! The HTTP server: connections, the layers every request passes, and what handlers are made of.

pub mod body;
mod connection;
pub mod endpoint;
pub mod extract;
mod legacy;
pub mod limits;
mod observe;
pub mod page;
pub mod scope;

use std::sync::Arc;

use axum::{
    Router,
    extract::{Request, State},
    http::{HeaderValue, Method, Uri, header},
    middleware::{from_fn, from_fn_with_state},
    response::{IntoResponse, Response},
    routing::get,
};
use serde_json::json;
use tower_http::{
    compression::{
        CompressionLayer, CompressionLevel, DefaultPredicate, Predicate, predicate::SizeAbove,
    },
    cors::{Any, CorsLayer},
};

pub use connection::{listen, reserve, serve};
pub use legacy::Call;

use crate::{
    account, ai,
    app::App,
    auth, dashboards, details, device,
    error::{Result, err},
    ext, filters, frontend, groups, ingest, invitations, issues, logs, mcp, members, metrics,
    monitor, oauth, overview, post_mortems, profiles, query, recovery, sdk, sessions, setup, spans,
    sso, symbols, tokens,
};
use extract::ClientIp;

/// Every route of the server.
pub fn router(app: Arc<App>) -> Router {
    let compression = CompressionLayer::new()
        .quality(CompressionLevel::Fastest)
        .compress_when(SizeAbove::new(1024).and(DefaultPredicate::new()));
    Router::new()
        .merge(legacy::routes())
        .merge(account::routes())
        .merge(ai::routes())
        .merge(auth::routes())
        .merge(dashboards::routes())
        .merge(details::routes())
        .merge(device::routes())
        .merge(invitations::routes())
        .merge(members::routes())
        .merge(oauth::routes())
        .merge(recovery::routes())
        .merge(setup::routes())
        .merge(sso::routes())
        .merge(tokens::routes())
        .merge(filters::routes())
        .merge(groups::routes())
        .merge(ingest::routes())
        .merge(issues::routes())
        .merge(logs::routes())
        .merge(mcp::routes())
        .merge(monitor::runner::routes())
        .merge(metrics::routes())
        .merge(overview::routes())
        .merge(post_mortems::routes())
        .merge(profiles::routes())
        .merge(query::routes())
        .merge(sessions::routes())
        .merge(symbols::routes())
        .merge(sdk::routes())
        .merge(spans::routes())
        .route("/health", get("OK"))
        .route("/version", get(version))
        .fallback(unrouted)
        .method_not_allowed_fallback(wrong_method)
        .layer(compression)
        .layer(from_fn(security_headers))
        .layer(from_fn(body::drain_unread))
        .layer(from_fn_with_state(app.clone(), observe::observe))
        .with_state(app)
}

async fn version() -> impl IntoResponse {
    axum::Json(json!({"version": crate::VERSION}))
}

/// Paths of the application this server is embedded in, then the dashboard.
async fn unrouted(
    State(app): State<Arc<App>>,
    client: ClientIp,
    request: Request,
) -> Result<Response> {
    if request.uri().path().starts_with("/api/") {
        ext::handle_route(app, client.0, request).await
    } else if api_only() {
        Err(err(404, "Not found"))
    } else {
        frontend::handle(app, request).await
    }
}

/// The application around this server may answer a path of ours for a method we do not.
async fn wrong_method(
    State(app): State<Arc<App>>,
    client: ClientIp,
    request: Request,
) -> Result<Response> {
    match ext::handle_route(app, client.0, request).await {
        Err(missing) if missing.status() == 404 => Err(err(405, "Method not allowed")),
        answer => answer,
    }
}

fn api_only() -> bool {
    std::env::var("API_ONLY").is_ok_and(|only| only == "true")
}

const FRAMED_NOWHERE: &str = "frame-ancestors 'none'; base-uri 'self'; form-action 'self'";
pub const FRAMED_ANYWHERE: &str = "base-uri 'self'; form-action 'self'";

/// Public status pages and shared dashboards may be shown in a frame, everything else may not. A
/// handler that sets its own policy keeps it.
async fn security_headers(uri: Uri, request: Request, next: axum::middleware::Next) -> Response {
    let path = uri.path();
    let frameable = path.starts_with("/api/status/")
        || path.starts_with("/status/")
        || path == "/embed/dashboard";
    let mut response = next.run(request).await;
    if response.extensions().get::<Bare>().is_some() {
        return response;
    }
    let headers = response.headers_mut();
    if !headers.contains_key(header::CONTENT_SECURITY_POLICY) {
        let policy = if frameable {
            FRAMED_ANYWHERE
        } else {
            headers.insert(header::X_FRAME_OPTIONS, HeaderValue::from_static("DENY"));
            FRAMED_NOWHERE
        };
        headers.insert(
            header::CONTENT_SECURITY_POLICY,
            HeaderValue::from_static(policy),
        );
    }
    headers.insert(
        header::REFERRER_POLICY,
        HeaderValue::from_static("strict-origin-when-cross-origin"),
    );
    headers.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    response
}

/// Marks a response whose headers are complete, such as one an extension relays.
#[derive(Clone)]
pub struct Bare;

/// Lets pages of any origin call a route. The credential is in a header a page has to know, so there
/// is no cookie to protect.
pub fn any_origin<const M: usize>(methods: [Method; M]) -> CorsLayer {
    CorsLayer::new().allow_origin(Any).allow_methods(methods)
}

/// `routes` for pages of other origins. The layer answers their preflights, which it only sees when
/// the routes already know what to do with a method they do not serve.
pub fn cross_origin(routes: Router<Arc<App>>, cors: CorsLayer) -> Router<Arc<App>> {
    routes.method_not_allowed_fallback(wrong_method).layer(cors)
}
