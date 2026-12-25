//! The attributes in a JSON column.

use crate::repositories::telemetry::store::attributes::VALUE;

/// Narrows the candidates to those with the text it binds.
pub const SEARCH: &str = " AND instr(lower(candidate),lower(?))>0";

/// Selects the values that `column` has for `key`, which joins what the statement binds.
pub fn values(column: &str, from: &str, key: &str, args: &mut Vec<String>) -> String {
    args.push(key.to_owned());
    format!(
        "SELECT {VALUE} AS candidate
                FROM (SELECT {column} AS attrs {from}) scoped,json_each(scoped.attrs) AS attr
                WHERE attr.key=?"
    )
}
