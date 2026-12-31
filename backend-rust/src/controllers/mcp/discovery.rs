//! Where OAuth clients learn how to sign in (RFC 8414 and RFC 9728).

use std::sync::Arc;

use axum::{Json, Router, http::Method, routing::get};
use serde::Serialize;

use super::cors;
use crate::{
    app::App,
    middleware::{cors::cross_origin, extract::BaseUrl},
};

pub const PROTECTED_RESOURCE: &str = "/.well-known/oauth-protected-resource";

const READ: &str = "traceway:read";
const WRITE: &str = "traceway:write";

pub fn routes() -> Router<Arc<App>> {
    let resource = |mount: &'static str, scopes: &'static [&'static str]| {
        get(move |BaseUrl(base): BaseUrl| async move {
            Json(ProtectedResource {
                resource: format!("{base}{mount}"),
                authorization_servers: [base],
                scopes_supported: scopes,
            })
        })
    };
    let routes = Router::new()
        .route("/.well-known/oauth-authorization-server", get(server))
        .route(PROTECTED_RESOURCE, resource("", &[READ, WRITE]))
        .route(
            &format!("{PROTECTED_RESOURCE}/mcp"),
            resource("/mcp", &[READ]),
        )
        .route(
            &format!("{PROTECTED_RESOURCE}/mcp/write"),
            resource("/mcp/write", &[WRITE]),
        );
    cross_origin(routes, cors([Method::GET]))
}

#[derive(Serialize)]
struct ProtectedResource {
    resource: String,
    authorization_servers: [String; 1],
    scopes_supported: &'static [&'static str],
}

#[derive(Serialize)]
struct AuthorizationServer {
    authorization_endpoint: String,
    token_endpoint: String,
    device_authorization_endpoint: String,
    registration_endpoint: String,
    issuer: String,
    grant_types_supported: [&'static str; 3],
    response_types_supported: [&'static str; 1],
    code_challenge_methods_supported: [&'static str; 1],
    token_endpoint_auth_methods_supported: [&'static str; 1],
    scopes_supported: [&'static str; 2],
}

async fn server(BaseUrl(base): BaseUrl) -> Json<AuthorizationServer> {
    Json(AuthorizationServer {
        authorization_endpoint: format!("{base}/oauth/authorize"),
        token_endpoint: format!("{base}/api/auth/token"),
        device_authorization_endpoint: format!("{base}/api/auth/device/authorize"),
        registration_endpoint: format!("{base}/api/oauth/register"),
        issuer: base,
        grant_types_supported: [
            "authorization_code",
            "urn:ietf:params:oauth:grant-type:device_code",
            "refresh_token",
        ],
        response_types_supported: ["code"],
        code_challenge_methods_supported: ["S256"],
        token_endpoint_auth_methods_supported: ["none"],
        scopes_supported: [READ, WRITE],
    })
}
