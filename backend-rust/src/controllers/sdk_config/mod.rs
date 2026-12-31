//! The rules and captures of remote SDK configuration.

mod captures;
mod rules;

use std::{collections::HashMap, sync::Arc};

use axum::{
    Json, Router,
    extract::State,
    routing::{delete, get, post, put},
};
use serde::Deserialize;
use uuid::Uuid;

use crate::{
    app::App,
    error::{Result, validation},
    ext,
    middleware::{
        endpoint::{Role, allow},
        extract::Body,
    },
    models::project::Project,
    sdk::{
        check,
        evaluate::{Evaluation, evaluate},
    },
};

pub fn routes() -> Router<Arc<App>> {
    use Role::{Project, ProjectWriter};
    Router::new()
        .route(
            "/api/sdk-config/rules",
            get(allow(Project, rules::list).agents_read())
                .post(allow(ProjectWriter, rules::create).agents_write()),
        )
        .route(
            "/api/sdk-config/rules/reorder",
            put(allow(ProjectWriter, rules::reorder).agents_write()),
        )
        .route(
            "/api/sdk-config/rules/{id}",
            put(allow(ProjectWriter, rules::update).agents_write())
                .delete(allow(ProjectWriter, rules::delete).agents_write()),
        )
        .route(
            "/api/sdk-config/preview",
            post(allow(Project, preview).agents_read()),
        )
        .route(
            "/api/sdk-config/captures",
            get(allow(Project, captures::list)).post(allow(ProjectWriter, captures::create)),
        )
        .route(
            "/api/sdk-config/captures/{id}",
            delete(allow(ProjectWriter, captures::cancel)),
        )
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Preview {
    attributes: HashMap<String, String>,
    instance_uid: String,
}

/// The document a client with these attributes would get.
pub fn preview(
    State(app): State<Arc<App>>,
    project: Project,
    Body(input): Body<Preview>,
) -> Result<Json<Evaluation>> {
    let instance = match input.instance_uid.as_str() {
        "" => Uuid::nil(),
        uid => Uuid::parse_str(uid).map_err(|_| validation("instanceUid must be a UUID"))?,
    };
    let mut attributes = input.attributes;
    attributes.retain(|_, value| !value.is_empty());
    if !input.instance_uid.is_empty() {
        attributes
            .entry("service.instance.id".into())
            .or_insert(input.instance_uid);
    }
    // Asked before the database is taken, which an extension may need to answer.
    let allowed = ext::permission(Some(project.org));
    let db = app.read()?;
    check(&db, &project.id)?;
    evaluate(&db, &project.id, &attributes, &instance, allowed).map(Json)
}
