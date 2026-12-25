//! Acknowledging and resolving a page, which also stops what is still queued for it.

use crate::{
    Connection, error::Result, notifications::delivery, repositories::transactional::pages,
    time::now,
};

/// Takes a page, and withdraws what is still queued for it. Returns whether the page was open.
pub fn acknowledge(db: &Connection, id: i64, user: Option<i64>, via: &str) -> Result<bool> {
    let changed = pages::acknowledge(db, id, user, via, &now())?;
    if changed {
        delivery::cancel_page(db, id)?;
    }
    Ok(changed)
}

/// Returns whether the page was unresolved.
pub fn resolve_by(db: &Connection, id: i64, user: Option<i64>) -> Result<bool> {
    let changed = pages::resolve(db, id, user, &now())?;
    if changed {
        delivery::cancel_page(db, id)?;
    }
    Ok(changed)
}

/// Resolves a page whose reason is gone, with what is still queued for it.
pub fn resolve(db: &Connection, id: i64) -> Result<bool> {
    resolve_by(db, id, None)
}
