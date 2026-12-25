//! Invitations to an organization.

use chrono::Utc;
use serde::Serialize;

use crate::{
    error::{Result, err},
    models::organization::OrgRole,
    time::date,
};

/// An invitation as the managers of the organization see it.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Invitation {
    pub id: i64,
    pub organization_id: i64,
    pub email: String,
    pub role: OrgRole,
    pub invited_by: i64,
    pub inviter_name: String,
    pub status: String,
    pub expires_at: String,
    pub created_at: String,
    #[serde(skip)]
    pub organization_name: String,
}

impl Invitation {
    /// The invitation, if it can still be accepted.
    pub fn open(self) -> Result<Self> {
        if self.status != "pending" {
            return Err(err(410, "Invitation has already been used or expired"));
        }
        if date(&self.expires_at)? <= Utc::now() {
            return Err(err(410, "Invitation has expired"));
        }
        Ok(self)
    }

    pub fn is_for(&self, email: &str) -> bool {
        self.email.eq_ignore_ascii_case(email)
    }
}
