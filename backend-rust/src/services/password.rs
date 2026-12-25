//! Passwords, and the addresses they belong to.

use std::env;

use axum::{extract::Request, middleware::Next, response::Response};

use crate::error::{Result, err, internal, invalid};

/// bcrypt ignores what comes after this many bytes.
const MAX_BYTES: usize = 72;
const MIN_CHARS: usize = 8;
const COST: u32 = 12;

/// Hashes a new password. It takes a quarter of a second, so not while the main database is held.
pub fn hash(password: &str) -> Result<String> {
    if !is_acceptable(password) {
        return Err(invalid());
    }
    bcrypt::hash(password, COST).map_err(internal)
}

pub fn is_acceptable(password: &str) -> bool {
    password.len() <= MAX_BYTES && password.chars().count() >= MIN_CHARS
}

/// Whether `password` is the one `hash` was made of. An account without a password has no such one.
pub fn matches(password: &str, hash: &str) -> bool {
    password.len() <= MAX_BYTES && bcrypt::verify(password, hash).unwrap_or(false)
}

/// Whether mail can be sent to `text`, as far as its form tells.
pub fn is_email(text: &str) -> bool {
    text.parse::<lettre::Address>()
        .is_ok_and(|address| address.domain().contains('.'))
}

/// Whether accounts sign in with a password here, and not through SSO alone.
pub fn enabled() -> bool {
    env::var("DISABLE_PASSWORD_LOGIN").as_deref() != Ok("true")
}

/// The layer around everything that only makes sense where passwords do.
pub async fn required(request: Request, next: Next) -> Result<Response> {
    if !enabled() {
        return Err(err(
            403,
            "Password login is disabled. Please use SSO to sign in.",
        ));
    }
    Ok(next.run(request).await)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_whole_password_matches() {
        let long = "x".repeat(MAX_BYTES);
        let hash = bcrypt::hash(&long, 4).unwrap();
        assert!(matches(&long, &hash));
        assert!(!matches(&format!("{long}y"), &hash));
        assert!(!matches("", ""));
    }

    #[test]
    fn an_address_has_a_domain() {
        assert!(is_email("jo.doe+x@example.com"));
        for text in [
            "",
            "nobody",
            "jo@localhost",
            "j.o@localhost",
            "a b@x.com",
            "@x.com",
        ] {
            assert!(!is_email(text), "{text}");
        }
    }
}
