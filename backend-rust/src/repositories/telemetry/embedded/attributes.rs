//! Tests of attributes in a JSON column.

use crate::{
    models::attribute_filter::AttributeFilter, repositories::telemetry::store::attributes::VALUE,
};

/// Whether any value of `map` contains the text it binds.
pub fn any_value(map: &str) -> String {
    format!(
        "EXISTS (SELECT 1 FROM json_each({map}) AS attr WHERE instr(lower({VALUE}),lower(?))>0)"
    )
}

/// The test of `map` that `filter` makes, and what the test binds.
pub fn test(filter: &AttributeFilter, map: &str) -> (String, Vec<String>) {
    let not = if filter.exclude { "NOT " } else { "" };
    let (key, value) = (filter.key.clone(), filter.value.clone());
    let matches = if filter.contains {
        format!("instr(lower({VALUE}),lower(?))>0")
    } else {
        format!("{VALUE}=?")
    };
    let test = format!(
        "{not}EXISTS (SELECT 1 FROM json_each({map}) AS attr WHERE attr.key=? AND {matches})"
    );
    (test, vec![key, value])
}
