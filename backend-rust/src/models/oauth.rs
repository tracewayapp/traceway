//! What the OAuth server remembers of clients and of what users let them do.

use crate::models::credential::Scope;

/// A program that registered itself.
pub struct Client {
    pub name: String,
    pub redirect_uris: Vec<String>,
}

/// An authorization code as it was given out.
pub struct Approved {
    pub user: i64,
    pub client: String,
    pub redirect_uri: String,
    pub challenge: String,
    pub scope: Scope,
    pub expires_at: String,
}

/// A refresh token, and whose it is.
pub struct RefreshToken {
    pub user: i64,
    pub email: String,
    pub client: String,
    pub scope: Scope,
    /// The tokens that replaced each other.
    pub family: String,
    pub revoked: bool,
    pub expires_at: String,
}

/// A sign-in on another device as the person who approves it sees it.
pub struct Waiting {
    pub client: String,
    pub status: String,
    pub expires_at: String,
    pub created_at: String,
}

/// A sign-in on another device as the device asks for it.
pub struct Polled {
    pub client: String,
    pub status: String,
    /// Who approved it.
    pub user: Option<i64>,
    pub last_polled_at: Option<String>,
    pub interval_seconds: i64,
}
