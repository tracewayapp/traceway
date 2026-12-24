//! What an exception happened in, for the notifications, which hold it as a `Value`.

use serde_json::{Value, json};

use super::owner as owners;
use crate::{app::App, error::Result};

/// What the exception `item` happened in, see `owner::find`.
pub fn owner(app: &App, project: &str, item: &Value) -> Result<Option<Value>> {
    let [trace, span, at] =
        ["traceId", "spanId", "recordedAt"].map(|key| item[key].as_str().unwrap_or_default());
    let owner = owners::find(app, project, trace, span, at)?;
    Ok(owner.map(|owner| json!(owner)))
}
