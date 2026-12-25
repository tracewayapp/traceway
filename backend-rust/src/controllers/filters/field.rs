//! Conditions on the fields every record has, as opposed to its attributes.

use serde::Deserialize;

use crate::{
    controllers::groups::contains,
    error::{Result, validation},
};

const MAX_FILTERS: usize = 20;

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

    /// The test of `column` with the value it binds.
    pub fn test(self, column: &str) -> String {
        match self {
            Self::Unset | Self::Is => format!("{column}=?"),
            Self::IsNot => format!("{column}<>?"),
            Self::Contains => contains(column),
            Self::Lacks => format!("NOT ({})", contains(column)),
        }
    }
}

pub fn check_count(filters: &[FieldFilter]) -> Result<()> {
    if filters.len() > MAX_FILTERS {
        return Err(validation(&format!(
            "A search takes at most {MAX_FILTERS} filters on built-in fields."
        )));
    }
    Ok(())
}
