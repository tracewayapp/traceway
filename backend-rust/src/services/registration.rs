//! Founding an organization, with everything an extension does when there is a new one.

use chrono::Utc;

use crate::{
    Connection, config::cloud_mode, error::Result, ext, repositories::transactional::organizations,
    time::stamp,
};

/// Whether there may be another organization: a self-hosted instance has one.
pub fn may_found(db: &Connection) -> Result<bool> {
    Ok(cloud_mode() || !organizations::exists(db)?)
}

/// Of two people who found the only organization of an instance at once, the second waits here for
/// what became of the first.
pub fn take_turn(tx: &Connection) -> Result<()> {
    if !cloud_mode() {
        organizations::lock_founding(tx)?;
    }
    Ok(())
}

/// Creates an organization that belongs to `owner`, which an extension can refuse.
pub fn found(
    tx: &Connection,
    owner: ext::CreatedUser,
    name: &str,
    timezone: &str,
    cookies: &str,
) -> Result<i64> {
    let created_at = Utc::now();
    let at = stamp(created_at);
    let id = organizations::insert(tx, name, timezone, &at)?;
    organizations::add_owner(tx, id, owner.id, &at)?;
    let organization = ext::CreatedOrg {
        id,
        name: name.into(),
        timezone: timezone.into(),
        created_at,
    };
    ext::organization_created(tx, organization, owner, cookies)?;
    Ok(id)
}
