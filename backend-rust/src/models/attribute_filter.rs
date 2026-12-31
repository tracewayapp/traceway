//! Filters on the attributes stored with a record.

use serde::Deserialize;

#[derive(Default, Deserialize)]
#[serde(default)]
pub struct AttributeFilter {
    pub key: String,
    pub value: String,
    pub exclude: bool,
    pub contains: bool,
}
