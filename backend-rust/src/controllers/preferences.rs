//! How a person likes the dashboard, wherever they sign in.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::State,
    routing::{get, put},
};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    error::{Result, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::Body,
    },
    time::now,
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route("/api/me/preferences", get(allow(Role::User, all)))
        .route(
            "/api/me/preferences/span-viewer",
            put(allow(Role::User, save::<SpanViewer>)),
        )
        .route(
            "/api/me/preferences/language",
            put(allow(Role::User, save::<Language>)),
        )
}

/// A group of settings, stored as one JSON document.
trait Preference: Default + Serialize + DeserializeOwned {
    const KEY: &'static str;

    fn check(&self) -> Result<()>;
}

#[derive(Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct SpanViewer {
    layout: String,
    self_time: bool,
    breakdown: bool,
    parent_box: bool,
}

impl Default for SpanViewer {
    fn default() -> Self {
        Self {
            layout: "tree".into(),
            self_time: false,
            breakdown: false,
            parent_box: false,
        }
    }
}

impl Preference for SpanViewer {
    const KEY: &'static str = "span_viewer";

    fn check(&self) -> Result<()> {
        match self.layout.as_str() {
            "tree" | "flame" => Ok(()),
            _ => Err(validation("layout must be tree or flame")),
        }
    }
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
struct Language {
    /// Empty for the language of the browser.
    locale: String,
}

impl Preference for Language {
    const KEY: &'static str = "language";

    fn check(&self) -> Result<()> {
        match self.locale.as_str() {
            "" | "en" | "zh-CN" => Ok(()),
            _ => Err(validation(
                "locale must be empty (browser default) or one of en, zh-CN",
            )),
        }
    }
}

fn all(State(app): State<Arc<App>>, user: Identity) -> Result<Json<Value>> {
    let db = app.read()?;
    Ok(Json(json!({
        "language": stored::<Language>(&db, user.id)?,
        "spanViewer": stored::<SpanViewer>(&db, user.id)?,
    })))
}

/// What the user chose, or the default when that is nothing this version understands.
fn stored<P: Preference>(db: &Connection, user: i64) -> Result<P> {
    let value: Option<String> = db
        .query_row(
            "SELECT value FROM user_preferences WHERE user_id=? AND pref_key=?",
            params![user, P::KEY],
            |row| row.get(0),
        )
        .optional()?;
    Ok(value
        .and_then(|value| serde_json::from_str::<P>(&value).ok())
        .filter(|preference| preference.check().is_ok())
        .unwrap_or_default())
}

fn save<P: Preference>(
    State(app): State<Arc<App>>,
    user: Identity,
    Body(preference): Body<P>,
) -> Result<Json<P>> {
    preference.check()?;
    app.db()?.execute(
        "INSERT INTO user_preferences(user_id,pref_key,value,updated_at) VALUES (?,?,?,?)
         ON CONFLICT(user_id,pref_key)
         DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at",
        params![user.id, P::KEY, json!(preference), now()],
    )?;
    Ok(Json(preference))
}
