//! The saved filters of pages without a URL parameter for each filter: the chips of the filter bar
//! in their order, each as JSON.

use std::borrow::Cow;

use serde::{Deserialize, Serialize};

use crate::error::{Result, internal, validation};

/// The key of the chip with the search text.
const TEXT: &str = "text";
/// Stands for the attributes, which have keys of their own.
const ATTRIBUTES: &str = "@";

#[derive(Deserialize, Serialize)]
struct Chip {
    kind: Kind,
    key: String,
    #[serde(default)]
    value: String,
    /// Only attributes have one.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    op: String,
}

#[derive(Clone, Copy, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
enum Kind {
    Text,
    Field,
    Attr,
}

/// What can be filtered by on `page`, unless its filters are no chips.
pub fn fields(page: &str) -> Option<&'static [&'static str]> {
    Some(match page {
        "ai-traces" | "tasks" => &[TEXT, "rootFilter"],
        "ai-conversations" => &[TEXT, "flagged", "model", "tool", "userId"],
        "ai-users" | "notification-history" | "profiles" => &[TEXT],
        "dashboards" => &["release", "os", "country", "server"],
        "endpoints" => &[TEXT, "methodFilter", "rootFilter"],
        "endpoint-traces" => &[TEXT, ATTRIBUTES],
        "issues" => &[TEXT, "searchType"],
        "monitors" => &[TEXT, "type"],
        "monitor-results" => &["result"],
        "post-mortems" => &[TEXT, "tags"],
        "on-call-pages" => &["status"],
        "profile-labels" | "visitor-paths" => &[ATTRIBUTES],
        "sessions" => &[TEXT, "ruleId", "triggerId", ATTRIBUTES],
        "slos" => &[TEXT, "kind"],
        _ => return None,
    })
}

/// Refuses chips that `page` cannot show and writes the others in one way.
pub fn check(page: &str, chips: &mut [Cow<str>]) -> Result<()> {
    let fields = fields(page).unwrap_or_default();
    let mut seen = Vec::new();
    for text in chips {
        let chip = serde_json::from_str::<Chip>(text)
            .ok()
            .filter(|chip| chip.fits(fields))
            .filter(|chip| chip.kind == Kind::Attr || !seen.contains(&chip.key))
            .ok_or_else(|| validation("Invalid condition for this page"))?;
        *text = serde_json::to_string(&chip).map_err(internal)?.into();
        if chip.kind != Kind::Attr {
            seen.push(chip.key);
        }
    }
    Ok(())
}

impl Chip {
    fn fits(&self, fields: &[&str]) -> bool {
        let key = self.key.as_str();
        match self.kind {
            Kind::Attr => {
                let is_complete = match self.op.as_str() {
                    "=" | "!=" | "~=" | "!~=" => true,
                    "?=" | "!?=" => self.value.is_empty(),
                    _ => false,
                };
                is_complete && !key.trim().is_empty() && fields.contains(&ATTRIBUTES)
            }
            kind => {
                (kind == Kind::Text) == (key == TEXT)
                    && key != ATTRIBUTES
                    && fields.contains(&key)
                    && self.op.is_empty()
                    && !self.value.trim().is_empty()
            }
        }
    }
}
