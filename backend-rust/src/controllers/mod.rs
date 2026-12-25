//! What the server answers: one module per subject, with its routes and handlers. The statements are
//! in `repositories`.

pub mod account;
pub mod ack;
pub mod ai;
pub mod auth;
pub mod check_results;
pub mod checks;
pub mod contact_methods;
pub mod dashboards;
pub mod details;
pub mod device;
pub mod email_preview;
pub mod escalation_policies;
pub mod filters;
pub mod frontend;
pub mod groups;
pub mod incidents;
pub mod invitations;
pub mod issues;
pub mod logs;
pub mod loki;
pub mod members;
pub mod metrics;
pub mod monitor_overview;
pub mod notification_channels;
pub mod notification_history;
pub mod notification_rules;
pub mod oauth;
pub mod opamp;
pub mod organizations;
pub mod otel;
pub mod overview;
pub mod page_lists;
pub mod pages;
pub mod password_reset;
pub mod post_mortems;
pub mod preferences;
pub mod profiles;
pub mod projects;
pub mod prometheus;
pub mod public_status;
mod query_params;
mod query_protocol;
pub mod runners;
pub mod schedules;
pub mod sdk_config;
pub mod sessions;
pub mod setup;
pub mod slos;
pub mod slow_endpoints;
pub mod spans;
pub mod sso;
pub mod status;
pub mod status_pages;
pub mod symbols;
pub mod teams;
pub mod tokens;

use std::sync::Arc;

use axum::{
    Router,
    extract::{Request, State},
    middleware::{from_fn, from_fn_with_state},
    response::{IntoResponse, Response},
    routing::get,
};
use serde_json::json;
use tower_http::compression::{
    CompressionLayer, CompressionLevel, DefaultPredicate, Predicate, predicate::SizeAbove,
};

use crate::{
    app::App,
    error::{Result, err},
    ext,
    middleware::{
        body, extract::ClientIp, method::wrong_method, observe, security_headers::security_headers,
    },
    services::mcp,
};

/// Every route of the server.
pub fn router(app: Arc<App>) -> Router {
    let compression = CompressionLayer::new()
        .quality(CompressionLevel::Fastest)
        .compress_when(SizeAbove::new(1024).and(DefaultPredicate::new()));
    Router::new()
        .merge(account::routes())
        .merge(ai::routes())
        .merge(auth::routes())
        .merge(dashboards::routes())
        .merge(details::routes())
        .merge(device::routes())
        .merge(invitations::routes())
        .merge(members::routes())
        .merge(oauth::routes())
        .merge(password_reset::routes())
        .merge(setup::routes())
        .merge(sso::routes())
        .merge(tokens::routes())
        .merge(filters::routes())
        .merge(groups::routes())
        .merge(otel::routes())
        .merge(issues::routes())
        .merge(logs::routes())
        .merge(mcp::routes())
        .merge(metrics::routes())
        .merge(notification_channels::routes())
        .merge(checks::routes())
        .merge(notification_history::routes())
        .merge(email_preview::routes())
        .merge(contact_methods::routes())
        .merge(ack::routes())
        .merge(page_lists::routes())
        .merge(pages::routes())
        .merge(escalation_policies::routes())
        .merge(schedules::routes())
        .merge(teams::routes())
        .merge(check_results::routes())
        .merge(notification_rules::routes())
        .merge(runners::routes())
        .merge(status::routes())
        .merge(overview::routes())
        .merge(post_mortems::routes())
        .merge(profiles::routes())
        .merge(prometheus::routes())
        .merge(loki::routes())
        .merge(sdk_config::routes())
        .merge(opamp::routes())
        .merge(sessions::routes())
        .merge(slos::routes())
        .merge(spans::routes())
        .merge(symbols::routes())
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

fn api_only() -> bool {
    std::env::var("API_ONLY").is_ok_and(|only| only == "true")
}
