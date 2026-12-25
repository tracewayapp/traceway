//! What Prometheus and Loki clients expect of HTTP beyond the answers themselves.

use axum::{
    Json,
    extract::Request,
    http::{HeaderValue, StatusCode, header},
    middleware::Next,
    response::{IntoResponse, Response},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use serde_json::json;

use crate::{
    error::Error,
    middleware::{
        endpoint::{Endpoint, Role, allow},
        extract::text,
    },
};

/// An endpoint of a query API, which agents may use too.
pub fn read<H, Args, M>(handler: H) -> Endpoint<H, Args, M> {
    allow(Role::Project, handler).agents_read()
}

/// Clients send a long query as a form.
macro_rules! reads {
    ($handler:ident) => {
        axum::routing::get(read($handler)).post(read($handler))
    };
}
pub(super) use reads;

/// Takes the password of Basic credentials for the token, since not every client can send a bearer.
pub async fn basic_auth(mut request: Request, next: Next) -> Response {
    let credentials = text(request.headers(), header::AUTHORIZATION);
    if let Some(token) = password(credentials)
        && let Ok(bearer) = HeaderValue::try_from(format!("Bearer {token}"))
    {
        request.headers_mut().insert(header::AUTHORIZATION, bearer);
    }
    next.run(request).await
}

fn password(credentials: &str) -> Option<String> {
    let (scheme, encoded) = credentials.split_once(' ')?;
    if !scheme.eq_ignore_ascii_case("basic") {
        return None;
    }
    let decoded = String::from_utf8(STANDARD.decode(encoded).ok()?).ok()?;
    decoded
        .split_once(':')
        .map(|(_, password)| password.to_owned())
}

/// Grafana shows the reason of a failure only in the envelope Prometheus puts it in.
pub async fn prometheus_errors(mut response: Response) -> Response {
    let Some(error) = response.extensions_mut().remove::<Error>() else {
        return response;
    };
    let kind = match error.status() {
        401 => "unauthorized",
        403 => "forbidden",
        404 => "not_found",
        422 => "execution",
        499 => "canceled",
        503 => "timeout",
        500.. => "internal",
        _ => "bad_data",
    };
    let body = json!({"status": "error", "errorType": kind, "error": error.reason()});
    answer((status(&error), Json(body)), error)
}

/// Loki answers a failure as plain text.
pub async fn loki_errors(mut response: Response) -> Response {
    match response.extensions_mut().remove::<Error>() {
        Some(error) => answer((status(&error), error.reason().to_owned()), error),
        None => response,
    }
}

/// Keeps the error with its answer, for the log and self-monitoring.
fn answer(answer: impl IntoResponse, error: Error) -> Response {
    let mut response = answer.into_response();
    response.extensions_mut().insert(error);
    response
}

fn status(error: &Error) -> StatusCode {
    StatusCode::from_u16(error.status()).expect("an error has a valid status")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_password_of_basic_credentials_is_the_token() {
        let basic = |pair: &str| format!("Basic {}", STANDARD.encode(pair));
        assert_eq!(password(&basic("any:twp_1")).as_deref(), Some("twp_1"));
        assert_eq!(password(&basic("twp_1")), None);
        assert_eq!(password("Bearer twp_1"), None);
    }
}
