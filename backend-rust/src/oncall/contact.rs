//! What a contact method means for a page: whether it works, where it leads and what it is called.

use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    json::object,
    models::contact_method::ContactMethod,
    notifications::adapters::sms::{self, Sms},
};

/// The settings of an email method. Without an address it is that of the account.
#[derive(Default, Deserialize)]
#[serde(default)]
pub struct Email {
    pub email: String,
}

impl ContactMethod {
    pub fn is_sms(&self) -> bool {
        self.method_type == "sms"
    }

    /// Whether a page can go out this way now.
    pub fn usable(&self) -> bool {
        self.enabled && self.verified && (!self.is_sms() || sms::enabled())
    }

    pub fn phone(&self) -> Sms {
        object(&self.config).unwrap_or_default()
    }

    fn email(&self) -> String {
        object::<Email>(&self.config).unwrap_or_default().email
    }

    /// The settings to send with. `account` is the address of the account.
    pub fn delivery_config(&self, account: &str) -> Value {
        if self.method_type != "email" {
            return self.config.clone();
        }
        let own = self.email();
        json!({"recipients": [if own.is_empty() { account } else { &own }]})
    }

    /// What the delivery log calls it. An address the owner typed in is not for everybody to read.
    pub fn target(&self, account: &str, name: &str) -> String {
        match self.method_type.as_str() {
            "email" => match self.email().as_str() {
                "" => format!("{account} (email)"),
                own => format!("{} (email)", masked(own)),
            },
            "sms" => format!("{} (sms)", self.phone().masked()),
            kind => format!("{name} ({kind})"),
        }
    }
}

fn masked(email: &str) -> String {
    match email.rfind('@') {
        None | Some(0) => email.into(),
        Some(at) => {
            let first: String = email.chars().take(1).collect();
            format!("{first}***{}", &email[at..])
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn method(kind: &str, config: Value) -> ContactMethod {
        ContactMethod {
            id: 1,
            user_id: 1,
            method_type: kind.into(),
            config,
            enabled: true,
            verified: true,
            created_at: String::new(),
        }
    }

    #[test]
    fn the_delivery_log_shows_no_private_address() {
        let target = |kind, config| method(kind, config).target("ann@example.com", "Ann");
        assert_eq!(target("email", json!({})), "ann@example.com (email)");
        assert_eq!(
            target("email", json!({"email": "ann@home.org"})),
            "a***@home.org (email)"
        );
        assert_eq!(
            target("sms", json!({"phoneNumber": "+12025550123"})),
            "***0123 (sms)"
        );
        assert_eq!(target("sms", json!({"phoneNumber": "+12"})), "*** (sms)");
        assert_eq!(target("slack", json!({})), "Ann (slack)");
    }

    #[test]
    fn email_goes_to_the_account_unless_another_address_is_given() {
        let config = |config| method("email", config).delivery_config("ann@example.com");
        assert_eq!(config(json!({}))["recipients"][0], "ann@example.com");
        let own = config(json!({"email": "ann@home.org"}));
        assert_eq!(own["recipients"][0], "ann@home.org");
    }
}
