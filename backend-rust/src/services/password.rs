//! Passwords, and the addresses they belong to.

use std::env;

use crate::error::{Result, internal, invalid};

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

/// Runs a dummy cost-12 verification when an email is unknown so login latency does not reveal
/// whether an account exists.
pub fn dummy_verify(password: &str) {
    const DUMMY: &str = "$2b$12$C6UzMDM.H6dfI/f/IKxGhu3p/qJ9J4z2P2Q8uC9R5E7B2fJ4z2P2O";
    let _ = matches(password, DUMMY);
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
        // Verify the dummy hash is valid bcrypt so it runs full work on unknown emails.
        assert!(
            !bcrypt::verify(
                "anything",
                "$2b$12$C6UzMDM.H6dfI/f/IKxGhu3p/qJ9J4z2P2Q8uC9R5E7B2fJ4z2P2O"
            )
            .unwrap()
        );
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
