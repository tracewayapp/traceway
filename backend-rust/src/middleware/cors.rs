//! Routes that pages of other origins may call.

use std::sync::Arc;

use axum::{Router, http::Method};
use tower_http::cors::{Any, CorsLayer};

use crate::{app::App, middleware::method::wrong_method};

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
