//! The headers that keep pages of this server out of frames and browsers from guessing.

use axum::{
    extract::Request,
    http::{HeaderValue, Uri, header},
    middleware::Next,
    response::Response,
};

const FRAMED_NOWHERE: &str = "frame-ancestors 'none'; base-uri 'self'; form-action 'self'";
pub const FRAMED_ANYWHERE: &str = "base-uri 'self'; form-action 'self'";

/// Public status pages and shared dashboards may be shown in a frame, everything else may not. A
/// handler that sets its own policy keeps it.
pub async fn security_headers(uri: Uri, request: Request, next: Next) -> Response {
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
