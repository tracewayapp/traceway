//! Issues as `Value`s, for the organization overview and the notifications.

use serde_json::{Value, json};

use super::{List, add_trends, owner as owners};
use crate::{
    app::App,
    date,
    error::{Result, invalid},
    http::page::Paginated,
};

/// The most issues of one project an organization's list is merged from.
const MAX_MERGED: u32 = 1000;

/// The issues of a project as its list answers them. `org` asks for up to `MAX_MERGED` at once and
/// adds the trends itself.
pub fn list(app: &App, _path: &str, body: &[u8], project: &str, org: bool) -> Result<Value> {
    let mut request: Value = serde_json::from_slice(body).map_err(|_| invalid())?;
    for key in ["fromDate", "toDate"] {
        request[key] = json!(date(request[key].as_str().unwrap_or_default())?);
    }
    let list: List = serde_json::from_value(request).map_err(|_| invalid())?;
    let page = if org {
        list.pagination.check_up_to(MAX_MERGED)?
    } else {
        list.pagination.check()?
    };
    let db = app.view(None)?;
    let (mut groups, total) = list.read(&db, project, page.size(), page.offset())?;
    if !org {
        add_trends(&db, project, &mut groups)?;
    }
    Ok(json!(Paginated {
        data: groups,
        pagination: page.of(total),
    }))
}

/// What the exception `item` happened in, see `owner::find`.
pub fn owner(app: &App, project: &str, item: &Value) -> Result<Option<Value>> {
    let [trace, span, at] =
        ["traceId", "spanId", "recordedAt"].map(|key| item[key].as_str().unwrap_or_default());
    let owner = owners::find(app, project, trace, span, at)?;
    Ok(owner.map(|owner| json!(owner)))
}
