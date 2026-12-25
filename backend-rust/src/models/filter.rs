//! What lists are filtered by: conditions on the fields every record has, as opposed to its
//! attributes, and suggestions of what to filter by.

use serde::{Deserialize, Serialize};

/// How a condition compares a field with its value.
#[derive(Clone, Copy, Default, PartialEq, Eq, Debug, Deserialize)]
pub enum Operator {
    /// Left out, which compares like `=`.
    #[default]
    #[serde(rename = "")]
    Unset,
    #[serde(rename = "=")]
    Is,
    #[serde(rename = "!=")]
    IsNot,
    #[serde(rename = "~=")]
    Contains,
    #[serde(rename = "!~=")]
    Lacks,
}

/// One more condition on a field. A search has one parameter for each field; further conditions on
/// the same field come as these, and all of them must hold.
#[derive(Default, Deserialize)]
#[serde(default)]
pub struct FieldFilter {
    pub field: String,
    pub op: Operator,
    pub value: String,
}

impl Operator {
    /// Whether it can be used with `value`, on a field that may be searched for a part of its text
    /// or only compared as a whole.
    pub fn takes(self, value: &str, searchable: bool) -> bool {
        match self {
            Self::Unset => true,
            Self::Is | Self::IsNot => !value.is_empty(),
            Self::Contains | Self::Lacks => !value.is_empty() && searchable,
        }
    }

    /// Whether it asks for one value, instead of a part of it or everything else.
    pub fn is_exact(self) -> bool {
        matches!(self, Self::Unset | Self::Is)
    }
}

/// Sent with the filters of a list to get suggestions instead of its rows: values of a `field` or
/// of the attribute `key`, or the attributes there are when both are empty.
#[derive(Default, Deserialize)]
#[serde(default)]
pub struct Suggest {
    pub key: String,
    pub field: String,
    pub search: String,
}

#[derive(Default, Serialize)]
pub struct Suggestions {
    pub suggestions: Vec<String>,
}

/// What a list answers.
#[derive(Serialize)]
#[serde(untagged)]
pub enum Listing<T> {
    Rows(T),
    Suggestions(Suggestions),
}
