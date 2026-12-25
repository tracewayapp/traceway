//! A new password for someone who forgot theirs, through a link sent to their address.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    middleware::from_fn,
    routing::{get, post},
};
use chrono::{TimeDelta, Utc};
use rusqlite::{OptionalExtension, params};
use serde::Deserialize;
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    app::App,
    error::{Result, err, invalid},
    middleware::{endpoint::public, extract::Body, passwords},
    monitoring,
    services::{mail, password},
    time::{now, stamp},
    unwind,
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

/// Mails a message to one address, after the answer: how long it takes would tell whether there is
/// an account.
pub fn deliver(email: &str, message: Value) {
    let recipients = json!({"recipients": [email]});
    unwind::detached(move || {
        if let Err(error) = mail::send(&recipients, &message) {
            monitoring::log(&format!("Failed to send email: {error}"));
        }
    });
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
    let requested = app.db()?.execute(
        "UPDATE users SET password_reset_token=?,password_reset_expires_at=?,
            password_reset_requested_at=?
         WHERE email=? AND
            (password_reset_requested_at IS NULL OR password_reset_requested_at<=?)",
        params![token, stamp(at + hour), stamp(at), email, stamp(at - hour)],
    )?;
    if requested > 0 {
        deliver(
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
    let email: Option<String> = app
        .read()?
        .query_row(
            "SELECT email FROM users WHERE password_reset_token=? AND password_reset_expires_at>?",
            params![token, now()],
            |row| row.get(0),
        )
        .optional()?;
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
    let changed = app.db()?.execute(
        "UPDATE users SET password=?,password_reset_token=NULL,password_reset_expires_at=NULL,
            password_reset_requested_at=NULL
         WHERE password_reset_token=? AND password_reset_expires_at>?",
        params![hash, token, now()],
    )?;
    if changed == 0 {
        return Err(err(400, "Invalid or expired reset token"));
    }
    Ok(Json(
        json!({"message": "Password has been reset successfully"}),
    ))
}
