//! Settings of the environment, read the same way everywhere.

pub mod dotenv;

use std::{env, str::FromStr};

/// The value of a variable that is set to something.
pub fn text(name: &str) -> Option<String> {
    let value = env::var(name).ok()?;
    let value = value.trim();
    (!value.is_empty()).then(|| value.to_owned())
}

/// A switch, or none when the variable holds neither yes nor no.
pub fn flag(name: &str) -> Option<bool> {
    parse_flag(&text(name)?)
}

/// A number, or none when the variable holds something else.
pub fn number<T: FromStr>(name: &str) -> Option<T> {
    text(name)?.parse().ok()
}

/// Traceway Cloud: many organizations on one instance, and nobody trusted with its network.
pub fn cloud_mode() -> bool {
    env::var("CLOUD_MODE").as_deref() == Ok("true")
}

fn parse_flag(value: &str) -> Option<bool> {
    match value {
        "1" | "t" | "T" | "TRUE" | "true" | "True" => Some(true),
        "0" | "f" | "F" | "FALSE" | "false" | "False" => Some(false),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::parse_flag;

    #[test]
    fn a_switch_is_on_off_or_unset() {
        assert_eq!(parse_flag("TRUE"), Some(true));
        assert_eq!(parse_flag("0"), Some(false));
        assert_eq!(parse_flag("yes"), None);
    }
}
