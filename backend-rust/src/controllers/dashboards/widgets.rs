//! Changing one widget of a dashboard at a time.

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
    http::StatusCode,
};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    app::App,
    error::{Error, Result, err, validation},
    middleware::{auth::Identity, extract::Body},
    models::dashboard::Widget,
    services::dashboards::{
        self,
        definition::{check_config, check_type},
    },
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Input {
    #[serde(default)]
    title: String,
    widget_type: String,
    /// An update without one keeps the widget's.
    config: Option<Value>,
}

impl Input {
    fn check(&mut self) -> Result<()> {
        self.widget_type = self.widget_type.trim().to_owned();
        check_type(&self.widget_type)?;
        if let Some(config) = &self.config {
            check_config(&self.widget_type, config)?;
        }
        self.title = self.title.trim().to_owned();
        if self.title.is_empty() {
            return Err(validation("Title is required."));
        }
        Ok(())
    }
}

pub fn no_widget() -> Error {
    err(404, "Widget not found")
}

pub fn add(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<i64>,
    Body(mut input): Body<Input>,
) -> Result<(StatusCode, Json<Widget>)> {
    let config = input.config.get_or_insert_with(|| json!({})).clone();
    input.check()?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut board = dashboards::editable(&tx, id, user.id)?;
    board.definition.widgets.push(Widget {
        id: String::new(),
        title: input.title,
        widget_type: input.widget_type,
        config,
    });
    board.definition.complete()?;
    dashboards::save(&tx, &mut board)?;
    tx.commit()?;
    let added = board.definition.widgets.pop().ok_or_else(no_widget)?;
    Ok((StatusCode::CREATED, Json(added)))
}

pub fn update(
    State(app): State<Arc<App>>,
    user: Identity,
    Path((id, widget)): Path<(i64, String)>,
    Body(mut input): Body<Input>,
) -> Result<Json<Widget>> {
    input.check()?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut board = dashboards::editable(&tx, id, user.id)?;
    let widgets = &mut board.definition.widgets;
    let changed = widgets
        .iter_mut()
        .find(|w| w.id == widget)
        .ok_or_else(no_widget)?;
    match input.config {
        Some(config) => changed.config = config,
        None if input.widget_type != changed.widget_type => {
            check_config(&input.widget_type, &changed.config)?;
        }
        None => {}
    }
    changed.title = input.title;
    changed.widget_type = input.widget_type;
    let changed = changed.clone();
    dashboards::save(&tx, &mut board)?;
    tx.commit()?;
    Ok(Json(changed))
}

/// Deleting a widget that is gone is not an error.
pub fn remove(
    State(app): State<Arc<App>>,
    user: Identity,
    Path((id, widget)): Path<(i64, String)>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut board = dashboards::editable(&tx, id, user.id)?;
    let before = board.definition.widgets.len();
    board.definition.widgets.retain(|w| w.id != widget);
    if board.definition.widgets.len() < before {
        dashboards::save(&tx, &mut board)?;
        tx.commit()?;
    }
    Ok(Json(json!({"deleted": true})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Order {
    widget_ids: Vec<String>,
}

pub fn reorder(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<i64>,
    Body(Order { widget_ids }): Body<Order>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut board = dashboards::editable(&tx, id, user.id)?;
    let widgets = &mut board.definition.widgets;
    let named: HashSet<_> = widget_ids.iter().collect();
    let known: HashSet<_> = widgets.iter().map(|w| &w.id).collect();
    if widget_ids.len() != widgets.len() || named != known {
        return Err(validation(
            "The widget list is out of date. Please refresh and try again.",
        ));
    }
    widgets.sort_by_key(|w| widget_ids.iter().position(|id| *id == w.id));
    dashboards::save(&tx, &mut board)?;
    tx.commit()?;
    Ok(Json(json!({"reordered": true})))
}
