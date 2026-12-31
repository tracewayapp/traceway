//! The name of a monitor, a channel, a rule or a status page.

use serde::Deserialize;

use crate::error::{Result, validation};

#[derive(Default, Deserialize)]
#[serde(from = "String")]
pub struct Name(String);

impl From<String> for Name {
    fn from(name: String) -> Self {
        Self(name.trim().into())
    }
}

impl Name {
    pub fn check(&self) -> Result<()> {
        if self.0.is_empty() {
            return Err(validation("Name is required."));
        }
        if self.0.len() > 200 {
            return Err(validation("Name must be 200 characters or fewer."));
        }
        Ok(())
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }
}
