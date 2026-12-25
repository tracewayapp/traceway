//! What a filter could be about: the attributes and values among the rows a list selects, beyond
//! the page it shows.

use std::time::{Duration, Instant};

use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, Serialize};

use crate::{
    app::App,
    controllers::spans::unread,
    db::telemetry,
    error::{Result, validation},
    repositories::telemetry::spans::SETTINGS,
};

/// Someone is typing, so a late answer is of no use.
const PATIENCE: Duration = Duration::from_secs(4);
const MAX_RANGE: TimeDelta = TimeDelta::days(90);
const MAX_KEY: usize = 512;
const MAX_FIELD: usize = 64;
const MAX_SEARCH: usize = 1024;
const MAX_LENGTH: usize = 256;
const LIMIT: usize = 40;

const UNAVAILABLE: &str = "Suggestions unavailable for this selection.";

/// Sent with the filters of a list to get suggestions instead of its rows: values of a `field` or
/// of the attribute `key`, or the attributes there are when both are empty.
#[derive(Default, Deserialize)]
#[serde(default)]
pub struct Suggest {
    key: String,
    field: String,
    search: String,
}

/// The rows to look at.
pub struct Source<'a> {
    /// The end of a SELECT, from its `FROM` on, and what it binds.
    pub from: &'a str,
    pub args: Vec<String>,
    /// The fields with suggestions, and their columns.
    pub fields: &'a [(&'a str, &'a str)],
    /// The columns with attributes, and what their keys start with in a filter.
    pub attributes: &'a [(&'a str, &'a str)],
}

#[derive(Default, Serialize)]
pub struct Suggestions {
    suggestions: Vec<String>,
}

/// What a list answers.
#[derive(Serialize)]
#[serde(untagged)]
pub enum Listing<T> {
    Rows(T),
    Suggestions(Suggestions),
}

/// A SELECT of the column `candidate`.
struct Candidates {
    sql: String,
    args: Vec<String>,
}

impl Suggest {
    /// Reads what `source` offers. `from` and `to` are the times it is limited to.
    pub fn read(
        &self,
        app: &App,
        (from, to): (DateTime<Utc>, DateTime<Utc>),
        source: Source,
    ) -> Result<Suggestions> {
        let too_long = self.key.len() > MAX_KEY
            || self.field.len() > MAX_FIELD
            || self.search.len() > MAX_SEARCH;
        if from >= to || to - from > MAX_RANGE || too_long {
            return Err(validation(
                "Invalid suggestion request or time range (maximum 90 days).",
            ));
        }
        let Candidates { sql, args } = self
            .candidates(&source)
            .ok_or_else(|| validation(UNAVAILABLE))?;
        let until = Instant::now() + PATIENCE;
        let suggestions =
            telemetry::collect(&*app.view(Some(until))?, &sql, args, |row| Ok(row.get(0)?))
                .map_err(|error| unread(error, until, UNAVAILABLE))?;
        Ok(Suggestions { suggestions })
    }

    /// The statement that reads the suggestions, unless `source` does not have what is asked for.
    fn candidates(&self, source: &Source) -> Option<Candidates> {
        let parts = if self.field.is_empty() {
            source
                .attributes
                .iter()
                .filter_map(|(column, prefix)| self.attributes(source, column, prefix))
                .collect()
        } else {
            vec![self.values_of_field(source)?]
        };
        if parts.is_empty() {
            return None;
        }
        let (selects, args): (Vec<_>, Vec<_>) =
            parts.into_iter().map(|part| (part.sql, part.args)).unzip();
        let mut args = args.concat();
        let mut test = format!("length(candidate) BETWEEN 1 AND {MAX_LENGTH}");
        let mut order = "candidate";
        if !self.search.is_empty() {
            test += if cfg!(feature = "pgch") {
                " AND positionCaseInsensitiveUTF8(candidate,?)>0"
            } else {
                " AND instr(lower(candidate),lower(?))>0"
            };
            args.push(self.search.clone());
            // What was typed in full comes first, where the limit cannot cut it off.
            order = "length(candidate),candidate";
        }
        let sql = format!(
            "SELECT candidate FROM ({}) candidates WHERE {test}
            GROUP BY candidate ORDER BY {order} LIMIT {LIMIT}{SETTINGS}",
            selects.join(" UNION ALL ")
        );
        Some(Candidates { sql, args })
    }

    fn values_of_field(&self, source: &Source) -> Option<Candidates> {
        let (_, column) = source
            .fields
            .iter()
            .find(|(name, _)| self.key.is_empty() && *name == self.field)?;
        Some(Candidates {
            sql: format!("SELECT {column} AS candidate {}", source.from),
            args: source.args.clone(),
        })
    }

    /// The keys in `column`, or the values of the key asked for if it can be in there. A key is
    /// compared as text: in a JSON path its dots and quotes would mean something.
    fn attributes(&self, source: &Source, column: &str, prefix: &str) -> Option<Candidates> {
        let from = source.from;
        let mut args = source.args.clone();
        if self.key.is_empty() {
            let sql = if cfg!(feature = "pgch") {
                format!(
                    "SELECT concat('{prefix}',arrayJoin(mapKeys({column}))) AS candidate {from}"
                )
            } else if cfg!(feature = "duckdb") {
                format!("SELECT '{prefix}'||unnest(json_keys({column})) AS candidate {from}")
            } else {
                format!(
                    "SELECT '{prefix}'||attr.key AS candidate
                    FROM (SELECT {column} AS attrs {from}) scoped,json_each(scoped.attrs) AS attr"
                )
            };
            return Some(Candidates { sql, args });
        }
        let key = self
            .key
            .strip_prefix(prefix)
            .filter(|key| !key.is_empty())?;
        let sql = if cfg!(feature = "pgch") {
            args.insert(0, key.to_owned());
            format!(
                "SELECT attrs[?] AS candidate FROM (SELECT {column} AS attrs {from}) scoped
                WHERE mapContains(attrs,?)"
            )
        } else {
            let value = if cfg!(feature = "duckdb") {
                "json_extract_string(attr.value,'$')"
            } else {
                "attr.value"
            };
            format!(
                "SELECT {value} AS candidate
                FROM (SELECT {column} AS attrs {from}) scoped,json_each(scoped.attrs) AS attr
                WHERE attr.key=?"
            )
        };
        args.push(key.to_owned());
        Some(Candidates { sql, args })
    }
}
