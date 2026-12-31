//! What a filter could be about: the attributes and values among the rows a list selects, beyond
//! the page it shows.

use super::{
    spans::SETTINGS,
    store::suggestions::{SEARCH, keys, values},
};
use crate::{
    db::telemetry,
    error::Result,
    models::filter::{Suggest, Suggestions},
};

const MAX_LENGTH: usize = 256;
const LIMIT: usize = 40;

/// The rows to look at.
pub struct Source<'a> {
    /// The end of a SELECT, from its `FROM` on, and what it binds.
    pub from: String,
    pub args: Vec<String>,
    /// The fields with suggestions, and their columns.
    pub fields: &'a [(&'a str, &'a str)],
    /// The columns with attributes, and what their keys start with in a filter.
    pub attributes: &'a [(&'a str, &'a str)],
}

/// A SELECT of the column `candidate`.
pub struct Candidates {
    sql: String,
    args: Vec<String>,
}

impl Candidates {
    /// The statement that reads what `suggest` asks for, unless `source` does not have it.
    pub fn new(suggest: &Suggest, source: &Source) -> Option<Self> {
        let parts = if suggest.field.is_empty() {
            source
                .attributes
                .iter()
                .filter_map(|(column, prefix)| attributes(suggest, source, column, prefix))
                .collect()
        } else {
            vec![values_of_field(suggest, source)?]
        };
        if parts.is_empty() {
            return None;
        }
        let (selects, args): (Vec<_>, Vec<_>) =
            parts.into_iter().map(|part| (part.sql, part.args)).unzip();
        let mut args = args.concat();
        let mut test = format!("length(candidate) BETWEEN 1 AND {MAX_LENGTH}");
        let mut order = "candidate";
        if !suggest.search.is_empty() {
            test += SEARCH;
            args.push(suggest.search.clone());
            // What was typed in full comes first, where the limit cannot cut it off.
            order = "length(candidate),candidate";
        }
        let sql = format!(
            "SELECT candidate FROM ({}) candidates WHERE {test}
            GROUP BY candidate ORDER BY {order} LIMIT {LIMIT}{SETTINGS}",
            selects.join(" UNION ALL ")
        );
        Some(Self { sql, args })
    }

    pub fn read(self, db: &telemetry::Connection) -> Result<Suggestions> {
        let suggestions = telemetry::collect(db, &self.sql, self.args, |row| Ok(row.get(0)?))?;
        Ok(Suggestions { suggestions })
    }
}

fn values_of_field(suggest: &Suggest, source: &Source) -> Option<Candidates> {
    let (_, column) = source
        .fields
        .iter()
        .find(|(name, _)| suggest.key.is_empty() && *name == suggest.field)?;
    Some(Candidates {
        sql: format!("SELECT {column} AS candidate {}", source.from),
        args: source.args.clone(),
    })
}

/// The keys in `column`, or the values of the key asked for if it can be in there. A key is
/// compared as text: in a JSON path its dots and quotes would mean something.
fn attributes(
    suggest: &Suggest,
    source: &Source,
    column: &str,
    prefix: &str,
) -> Option<Candidates> {
    let from = &source.from;
    let mut args = source.args.clone();
    if suggest.key.is_empty() {
        let sql = keys(column, prefix, from);
        return Some(Candidates { sql, args });
    }
    let key = suggest
        .key
        .strip_prefix(prefix)
        .filter(|key| !key.is_empty())?;
    let sql = values(column, from, key, &mut args);
    Some(Candidates { sql, args })
}
