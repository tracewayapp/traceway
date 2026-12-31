//! Tests of the fields every record has, as opposed to its attributes.

use crate::{db::telemetry::contains, models::filter::Operator};

/// The test of `column` with the value it binds.
pub fn test(column: &str, operator: Operator) -> String {
    match operator {
        Operator::Unset | Operator::Is => format!("{column}=?"),
        Operator::IsNot => format!("{column}<>?"),
        Operator::Contains => contains(column),
        Operator::Lacks => format!("NOT ({})", contains(column)),
    }
}
