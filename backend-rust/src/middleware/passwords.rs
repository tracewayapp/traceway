//! Routes that exist only where accounts sign in with a password.

use axum::{extract::Request, middleware::Next, response::Response};

use crate::{
    error::{Result, err},
    services::password,
};

/// The layer around everything that only makes sense where passwords do.
pub async fn required(request: Request, next: Next) -> Result<Response> {
    if !password::enabled() {
        return Err(err(
            403,
            "Password login is disabled. Please use SSO to sign in.",
        ));
    }
    Ok(next.run(request).await)
}
