//! Status pages, the incidents they show, and the monitors of a whole organization.

use std::sync::Arc;

use axum::Router;

use super::{incidents, monitor_overview, public_status, status_pages};
use crate::app::App;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .merge(incidents::routes())
        .merge(monitor_overview::routes())
        .merge(status_pages::routes())
        .merge(public_status::routes())
}
