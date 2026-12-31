//! People with an account.

use serde::Serialize;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct User {
    pub id: i64,
    pub email: String,
    pub name: String,
    pub created_at: String,
}

/// The address of an account, and whether its owner is known to own it.
pub struct Address {
    pub email: String,
    pub verified: bool,
}
