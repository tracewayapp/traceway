//! Status pages, the incidents they show, and the monitors of a whole organization.

use std::sync::Arc;

use axum::Router;

use crate::app::App;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .merge(crate::controllers::incidents::routes())
        .merge(crate::controllers::monitor_overview::routes())
        .merge(crate::controllers::status_pages::routes())
        .merge(crate::controllers::public_status::routes())
}
