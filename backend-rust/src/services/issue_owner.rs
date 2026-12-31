//! What an exception happened in, for whoever shows or reports one.

use crate::{app::App, error::Result, models::issue::Owner, repositories::telemetry::issue_owners};

pub fn find(
    app: &App,
    project: &str,
    trace: &str,
    span: &str,
    recorded_at: &str,
) -> Result<Option<Owner>> {
    if trace.is_empty() || span.is_empty() {
        return Ok(None);
    }
    issue_owners::find(&*app.view(None)?, project, trace, span, recorded_at)
}
