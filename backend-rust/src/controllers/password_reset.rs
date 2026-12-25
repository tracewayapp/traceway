//! A new password for someone who forgot theirs, through a link sent to their address.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    middleware::from_fn,
    routing::{get, post},
};
use chrono::{TimeDelta, Utc};
use serde::Deserialize;
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    app::App,
    error::{Result, err, invalid},
    middleware::{endpoint::public, extract::Body, passwords},
    repositories::transactional::users,
    services::{mail, password},
    time::{now, stamp},
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/forgot-password",
            post(public(request).per_ip(5).body_limit(64 << 10)),
        )
        .route(
            "/api/password-reset/{token}",
            get(public(check).per_ip(30)).post(public(reset).per_ip(10).body_limit(64 << 10)),
        )
        .route_layer(from_fn(passwords::required))
}

#[derive(Deserialize)]
struct Request {
    email: String,
}

fn request(
    State(app): State<Arc<App>>,
    Body(Request { email }): Body<Request>,
) -> Result<Json<Value>> {
    if !password::is_email(&email) {
        return Err(invalid());
    }
    let token = Uuid::new_v4().to_string();
    let at = Utc::now();
    let hour = TimeDelta::hours(1);
    // One message an hour, however often somebody asks.
    let new = users::Reset {
        token: &token,
        expires_at: &stamp(at + hour),
        requested_at: &stamp(at),
    };
    let requested = users::request_reset(&*app.db()?, &email, &new, &stamp(at - hour))?;
    if requested {
        mail::send_later(
            &email,
            json!({
                "Subject": "Reset your Traceway password",
                "Body": "Use the link below to reset your Traceway password. This link expires in one hour.",
                "URL": format!("/reset-password?token={token}"),
                "Email": {"Template": "password_reset"},
            }),
        );
    }
    Ok(Json(json!({
        "message": "If an account exists with this email, a password reset link will be sent to it.",
    })))
}

fn check(State(app): State<Arc<App>>, Path(token): Path<String>) -> Result<Json<Value>> {
    let email = users::email_by_reset(&*app.read()?, &token, &now())?;
    Ok(Json(match email {
        Some(email) => json!({"valid": true, "email": email}),
        None => json!({"valid": false}),
    }))
}

#[derive(Deserialize)]
struct Reset {
    password: String,
}

fn reset(
    State(app): State<Arc<App>>,
    Path(token): Path<String>,
    Body(input): Body<Reset>,
) -> Result<Json<Value>> {
    let hash = password::hash(&input.password)?;
    if !users::reset_password(&*app.db()?, &token, &hash, &now())? {
        return Err(err(400, "Invalid or expired reset token"));
    }
    Ok(Json(
        json!({"message": "Password has been reset successfully"}),
    ))
}
