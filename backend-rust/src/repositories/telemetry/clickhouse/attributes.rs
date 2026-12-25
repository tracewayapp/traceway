//! Tests of attributes in a Map.

use crate::models::attribute_filter::AttributeFilter;

/// Whether any value of `map` contains the text it binds.
pub fn any_value(map: &str) -> String {
    format!("arrayExists(v -> positionCaseInsensitiveUTF8(v,?)>0,mapValues({map}))")
}

/// The test of `map` that `filter` makes, and what the test binds.
pub fn test(filter: &AttributeFilter, map: &str) -> (String, Vec<String>) {
    let not = if filter.exclude { "NOT " } else { "" };
    let (key, value) = (filter.key.clone(), filter.value.clone());
    let matches = if filter.contains {
        format!("positionCaseInsensitiveUTF8({map}[?],?)>0")
    } else {
        format!("{map}[?]=?")
    };
    let test = format!("{not}(mapContains({map},?) AND {matches})");
    (test, vec![key.clone(), key, value])
}

/// The text a column of attributes holds under `key`.
pub fn text(column: &str, key: &str) -> String {
    format!("{column}['{key}']")
}
