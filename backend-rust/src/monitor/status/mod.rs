//! Status pages, the incidents they show, and the monitors of a whole organization.

mod incidents;
mod overview;
mod pages;
mod public;

use std::sync::Arc;

use axum::Router;

use crate::app::App;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .merge(incidents::routes())
        .merge(overview::routes())
        .merge(pages::routes())
        .merge(public::routes())
}
