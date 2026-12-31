//! The attributes in a Map.

/// Narrows the candidates to those with the text it binds.
pub const SEARCH: &str = " AND positionCaseInsensitiveUTF8(candidate,?)>0";

/// Selects the keys in `column`, after `prefix`.
pub fn keys(column: &str, prefix: &str, from: &str) -> String {
    format!("SELECT concat('{prefix}',arrayJoin(mapKeys({column}))) AS candidate {from}")
}

/// Selects the values that `column` has for `key`, which joins what the statement binds.
pub fn values(column: &str, from: &str, key: &str, args: &mut Vec<String>) -> String {
    args.insert(0, key.to_owned());
    args.push(key.to_owned());
    format!(
        "SELECT attrs[?] AS candidate FROM (SELECT {column} AS attrs {from}) scoped
                WHERE mapContains(attrs,?)"
    )
}
