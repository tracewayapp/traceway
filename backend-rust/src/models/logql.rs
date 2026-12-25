//! What a log query asks of the stored records, and a record as it reads one.

use std::collections::BTreeMap;

pub const UNKNOWN_SERVICE: &str = "unknown_service";
/// The levels in the order `log_level::LEVEL_SQL` numbers them.
pub const LEVELS: [&str; 7] = [
    "unknown", "trace", "debug", "info", "warn", "error", "critical",
];

/// A label SQL can read.
#[derive(Clone, Debug, PartialEq)]
pub enum Field {
    Service,
    Level,
    /// The first non-empty attribute of the name among those of the resource, the log and the scope.
    Attribute(String),
}

/// The field has one of the values, or with `negate` none of them.
#[derive(Clone, Debug)]
pub struct Condition {
    pub field: Field,
    pub values: Vec<String>,
    pub negate: bool,
}

#[derive(Clone, Default)]
pub struct Filter {
    pub conditions: Vec<Condition>,
    /// Sets of conditions, one of which must hold as a whole.
    pub any: Vec<Vec<Condition>>,
    pub contains: Vec<String>,
    pub excludes: Vec<String>,
}

#[derive(Clone, Copy, PartialEq)]
pub enum Order {
    Any,
    OldestFirst,
    NewestFirst,
}

/// The records after a time up to another, both in nanoseconds.
pub struct Scan<'a> {
    pub filter: &'a Filter,
    pub after: i64,
    pub until: i64,
    pub order: Order,
    pub limit: Option<usize>,
}

/// Counts lines in buckets of time and groups of field values.
pub struct Count<'a> {
    pub filter: &'a Filter,
    /// Where the first bucket begins. One holds the lines after its start up to its end.
    pub origin: i64,
    pub until: i64,
    /// How many nanoseconds a bucket is long.
    pub width: i64,
    pub by: &'a [Field],
    /// The most lines to read.
    pub limit: usize,
}

pub struct Group {
    /// The end of the bucket, in nanoseconds.
    pub at: i64,
    pub values: Vec<String>,
    pub lines: usize,
    pub bytes: usize,
}

type Labels = BTreeMap<String, String>;

/// What a log query reads of a stored record.
#[derive(Default)]
pub struct Record {
    pub at: i64,
    pub service: String,
    pub body: String,
    pub trace_id: String,
    pub span_id: String,
    pub scope_name: String,
    pub severity_text: String,
    pub severity_number: u8,
    pub resource: Labels,
    pub log: Labels,
    pub scope: Labels,
}
