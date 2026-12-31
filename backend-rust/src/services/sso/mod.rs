//! Signing in through another provider.

use std::env;

pub mod cookies;
pub mod pending;
pub mod provider;

pub fn setting(name: &str) -> String {
    env::var(name).unwrap_or_default()
}
