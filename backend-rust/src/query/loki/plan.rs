use super::*;
use promql_parser::label::{MatchOp, Matcher};

pub(super) const LEVELS: [&str; 7] = [
    "unknown", "trace", "debug", "info", "warn", "error", "critical",
];
pub(super) const UNKNOWN_SERVICE: &str = "unknown_service";
const LEVEL_SQL: &str = "CASE WHEN UPPER(severity_text) IN ('FATAL','CRITICAL') THEN 6 WHEN UPPER(severity_text)='ERROR' THEN 5 WHEN UPPER(severity_text) IN ('WARN','WARNING') THEN 4 WHEN UPPER(severity_text)='INFO' THEN 3 WHEN UPPER(severity_text)='DEBUG' THEN 2 WHEN UPPER(severity_text)='TRACE' THEN 1 WHEN severity_number>=21 THEN 6 WHEN severity_number>=17 THEN 5 WHEN severity_number>=13 THEN 4 WHEN severity_number>=9 THEN 3 WHEN severity_number>=5 THEN 2 WHEN severity_number>=1 THEN 1 ELSE 0 END";
const MAX_GROUP_VALUE: usize = 256;

pub(super) fn level_of(text: &str, number: u8) -> usize {
    match text.to_uppercase().as_str() {
        "FATAL" | "CRITICAL" => 6,
        "ERROR" => 5,
        "WARN" | "WARNING" => 4,
        "INFO" => 3,
        "DEBUG" => 2,
        "TRACE" => 1,
        _ => number.div_ceil(4).min(6) as usize,
    }
}

#[derive(Clone, Debug, PartialEq)]
pub(super) enum Field {
    Service,
    Level,
    Attribute(String),
}

#[derive(Clone, Debug)]
pub(super) struct Condition {
    pub field: Field,
    pub values: Vec<String>,
    pub negate: bool,
}

#[derive(Clone, Default)]
pub(super) struct Filter {
    pub conditions: Vec<Condition>,
    pub alternatives: Vec<Vec<Condition>>,
    pub contains: Vec<String>,
    pub excludes: Vec<String>,
}

/// What SQL can apply of a log expression. The filter may keep lines the
/// expression drops; `exact` says it keeps exactly the lines the expression
/// keeps, with their text and labels unchanged, so SQL can also count and limit them.
#[derive(Clone, Default)]
pub(super) struct Plan {
    pub filter: Filter,
    pub exact: bool,
    pub body_search: bool,
}

/// The kinds of pipeline stage the plan tells apart.
pub(super) enum Kind {
    Line(String, Vec<String>),
    Parser {
        unpack: bool,
    },
    Decolorize,
    LineFormat(String),
    LabelFormat(Vec<String>),
    /// The string matchers of a filter of comparisons joined with and, and
    /// whether it compares numbers.
    LabelFilter(Option<Vec<Matcher>>, bool),
    Drop(Vec<String>),
    Keep,
    Unwrap,
}

/// The column or attribute a label is read from in SQL, when there is exactly one.
pub(super) fn sql_field(name: &str) -> Option<Field> {
    match name {
        "service_name" => return Some(Field::Service),
        "detected_level" => return Some(Field::Level),
        _ => {}
    }
    let first = name.bytes().next()?;
    (name.bytes().all(|c| c.is_ascii_alphanumeric()) && !first.is_ascii_digit())
        .then(|| Field::Attribute(name.into()))
}

/// The literal strings a regular expression matches exactly, when it is a list
/// of alternatives without metacharacters.
fn set_matches(regex: &str) -> Option<Vec<String>> {
    let mut out = vec![String::new()];
    let mut chars = regex.chars();
    while let Some(c) = chars.next() {
        match c {
            '|' => out.push(String::new()),
            '\\' => {
                let next = chars.next()?;
                if next.is_ascii_alphanumeric() {
                    return None;
                }
                out.last_mut()?.push(next)
            }
            '.' | '+' | '*' | '?' | '(' | ')' | '[' | ']' | '{' | '}' | '^' | '$' => return None,
            c => out.last_mut()?.push(c),
        }
    }
    out.sort();
    out.dedup();
    Some(out)
}

pub(super) fn matcher_condition(m: &Matcher) -> Option<Condition> {
    let field = sql_field(&m.name)?;
    if field == Field::Level {
        let values = LEVELS
            .iter()
            .filter(|v| m.is_match(v))
            .map(|v| v.to_string())
            .collect();
        return Some(Condition {
            field,
            values,
            negate: false,
        });
    }
    let (values, negate) = match &m.op {
        MatchOp::Equal => (vec![m.value.clone()], false),
        MatchOp::NotEqual => (vec![m.value.clone()], true),
        MatchOp::Re(_) => (set_matches(&m.value)?, false),
        MatchOp::NotRe(_) => (set_matches(&m.value)?, true),
    };
    Some(Condition {
        field,
        values,
        negate,
    })
}

fn is_error_label(name: &str) -> bool {
    name == "__error__" || name == "__error_details__"
}

pub(super) fn plan(matchers: &[Matcher], stages: &[Kind]) -> Plan {
    let mut p = Plan {
        exact: !stages.iter().any(|s| matches!(s, Kind::Unwrap)),
        body_search: searches_body(stages),
        ..Default::default()
    };
    for m in matchers {
        match matcher_condition(m) {
            Some(c) => p.filter.conditions.push(c),
            None => p.exact = false,
        }
    }
    let (mut line_changed, mut labels_changed, mut may_err) = (false, false, false);
    for stage in stages {
        match stage {
            Kind::Unwrap => break,
            Kind::Line(op, values) => {
                if line_changed {
                    p.exact = false
                } else if op == "|=" && values.len() == 1 {
                    p.filter.contains.push(values[0].clone())
                } else if op == "!=" {
                    p.filter.excludes.extend(values.iter().cloned())
                } else {
                    p.exact = false
                }
            }
            Kind::LabelFilter(matchers, numbers) => {
                match matchers
                    .as_deref()
                    .and_then(|m| filter_conditions(m, may_err))
                {
                    Some(conditions) if !labels_changed => p.filter.conditions.extend(conditions),
                    _ => p.exact = false,
                }
                may_err = may_err || *numbers;
            }
            Kind::Drop(names) => {
                if !names.iter().all(|n| is_error_label(n)) {
                    labels_changed = true;
                    p.exact = false;
                }
            }
            Kind::Decolorize | Kind::LineFormat(_) => {
                line_changed = true;
                p.exact = false;
                may_err = true;
            }
            Kind::Parser { unpack } => {
                line_changed = line_changed || *unpack;
                labels_changed = true;
                may_err = true;
                p.exact = false;
            }
            Kind::LabelFormat(_) | Kind::Keep => {
                labels_changed = true;
                may_err = true;
                p.exact = false;
            }
        }
    }
    p
}

fn searches_body(stages: &[Kind]) -> bool {
    let mut body_labels = false;
    let mut post_unwrap = false;
    let mut unwrapped = false;
    for stage in stages {
        if unwrapped {
            post_unwrap = true;
            continue;
        }
        match stage {
            Kind::Line(..) => return true,
            Kind::Parser { .. } => body_labels = true,
            Kind::LineFormat(t) => body_labels = body_labels || t.contains("__line__"),
            Kind::LabelFormat(ts) => {
                body_labels = body_labels || ts.iter().any(|t| t.contains("__line__"))
            }
            Kind::LabelFilter(..) if body_labels => return true,
            Kind::Unwrap => unwrapped = true,
            _ => {}
        }
    }
    body_labels && post_unwrap
}

fn filter_conditions(matchers: &[Matcher], may_err: bool) -> Option<Vec<Condition>> {
    let mut out = vec![];
    for m in matchers {
        if is_error_label(&m.name) && !may_err {
            if !m.is_match("") {
                out.push(Condition {
                    field: Field::Level,
                    values: vec![],
                    negate: false,
                });
            }
            continue;
        }
        out.push(matcher_condition(m)?);
    }
    Some(out)
}

impl Plan {
    /// A selector such as service_name=~".+" still scans every body, so a long
    /// search needs a positive constraint the store can apply.
    pub fn check_body_search(&self, span: i64) -> Result<()> {
        if !self.body_search || span <= UNSCOPED_SEARCH {
            return Ok(());
        }
        for c in &self.filter.conditions {
            if c.negate || c.values.iter().any(String::is_empty) {
                continue;
            }
            if c.field != Field::Level || c.values.len() < LEVELS.len() {
                return Ok(());
            }
        }
        Err(err(
            400,
            "body search over more than 24 hours requires a specific service, level or attribute filter; narrow the range or add a filter such as service_name=\"api\"",
        ))
    }
}

fn field_sql(f: &Field) -> String {
    match f {
        Field::Service => "service_name".into(),
        Field::Level => format!("({LEVEL_SQL})"),
        Field::Attribute(key) if cfg!(feature = "pgch") => {
            let key = format!("'{key}'");
            format!(
                "multiIf(resource_attributes[{key}]!='',resource_attributes[{key}],log_attributes[{key}]!='',log_attributes[{key}],scope_attributes[{key}])"
            )
        }
        Field::Attribute(key) => {
            let function = if cfg!(feature = "duckdb") {
                "json_extract_string"
            } else {
                "json_extract"
            };
            let read = |column: &str| format!("NULLIF({function}({column},'$.\"{key}\"'),'')");
            format!(
                "COALESCE({},{},{},'')",
                read("resource_attributes"),
                read("log_attributes"),
                read("scope_attributes")
            )
        }
    }
}

fn text(expr: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("toString({expr})")
    } else {
        format!("CAST({expr} AS VARCHAR)")
    }
}

fn conditions_sql(conditions: &[Condition], args: &mut Vec<String>) -> String {
    let mut terms = vec![];
    for c in conditions {
        let values: Vec<String> = match c.field {
            Field::Service => c
                .values
                .iter()
                .flat_map(|v| match v.as_str() {
                    "" => vec![],
                    UNKNOWN_SERVICE => vec![String::new(), v.clone()],
                    _ => vec![v.clone()],
                })
                .collect(),
            Field::Level => {
                let codes: Vec<String> = c
                    .values
                    .iter()
                    .filter_map(|v| LEVELS.iter().position(|l| l == v))
                    .map(|code| code.to_string())
                    .collect();
                if codes.is_empty() {
                    if !c.negate {
                        terms.push("1=0".to_string());
                    }
                    continue;
                }
                let op = if c.negate { "NOT IN" } else { "IN" };
                terms.push(format!(
                    "{} {op} ({})",
                    field_sql(&c.field),
                    codes.join(",")
                ));
                continue;
            }
            Field::Attribute(_) => c.values.clone(),
        };
        if values.is_empty() {
            if !c.negate {
                terms.push("1=0".to_string());
            }
            continue;
        }
        let op = if c.negate { "NOT IN" } else { "IN" };
        terms.push(format!(
            "{} {op} ({})",
            field_sql(&c.field),
            vec!["?"; values.len()].join(",")
        ));
        args.extend(values);
    }
    if terms.is_empty() {
        "1=1".into()
    } else {
        terms.join(" AND ")
    }
}

/// Time bounds as the store compares them: each driver keeps its own precision.
fn bound(ns: i64) -> Result<String> {
    // fromUnixTimestamp64Nano keeps every nanosecond; DuckDB's TIMESTAMP holds microseconds.
    let scale = if cfg!(feature = "duckdb") { 1000 } else { 1 };
    Ok(stamp(DateTime::from_timestamp_nanos(
        ns.div_euclid(scale) * scale,
    )))
}

impl Filter {
    /// The WHERE clause for the lines after `after` up to `until`, both nanoseconds.
    pub fn sql(&self, id: &str, after: i64, until: i64, args: &mut Vec<String>) -> Result<String> {
        args.extend([id.to_string(), bound(after)?, bound(until)?]);
        let mut clauses = vec!["project_id=? AND timestamp>? AND timestamp<=?".to_string()];
        if !self.conditions.is_empty() {
            clauses.push(conditions_sql(&self.conditions, args));
        }
        if !self.alternatives.is_empty() {
            let groups: Vec<_> = self
                .alternatives
                .iter()
                .map(|g| conditions_sql(g, args))
                .collect();
            clauses.push(format!("({})", groups.join(" OR ")));
        }
        for s in &self.contains {
            clauses.push("instr(body,?)>0".into());
            args.push(s.clone());
        }
        for s in &self.excludes {
            clauses.push("instr(body,?)=0".into());
            args.push(s.clone());
        }
        Ok(clauses.join(" AND "))
    }
}

pub(super) struct Count<'a> {
    pub filter: &'a Filter,
    pub origin: i64,
    pub until: i64,
    pub bucket: i64,
    pub group_by: &'a [Field],
    pub input_limit: usize,
}

pub(super) struct CountRow {
    pub bucket: i64,
    pub values: Vec<String>,
    pub count: i64,
    pub bytes: i64,
}

/// Counts the lines and their bytes per bucket and group: bucket k holds the
/// lines after origin + (k-1)*bucket up to origin + k*bucket. None when the
/// groups exceed what may be held.
pub(super) fn count(
    db: &telemetry::Connection,
    id: &str,
    q: &Count,
) -> Result<Option<Vec<CountRow>>> {
    let (origin, b) = (q.origin, q.bucket);
    let bucket = if cfg!(feature = "pgch") {
        format!("intDiv(toUnixTimestamp64Nano(timestamp)-({origin})+{b}-1,{b})")
    } else if cfg!(feature = "duckdb") {
        format!("CAST((epoch_ns(timestamp)-({origin})+{b}-1)//{b} AS BIGINT)")
    } else {
        format!(
            "((CAST(strftime('%s',substr(timestamp,1,19)) AS INTEGER)*1000000000+CAST(substr(timestamp,21,9) AS INTEGER))-({origin})+{b}-1)/{b}"
        )
    };
    let size = if cfg!(feature = "pgch") {
        "length(body)"
    } else if cfg!(feature = "duckdb") {
        "strlen(body)"
    } else {
        "length(CAST(body AS BLOB))"
    };
    let mut keys = vec!["bucket".to_string()];
    let mut fields = vec![
        format!("{bucket} AS bucket"),
        format!("{size} AS line_bytes"),
    ];
    for (i, f) in q.group_by.iter().enumerate() {
        let value = if *f == Field::Level {
            text(&field_sql(f))
        } else {
            format!(
                "coalesce(substr({},1,{}),'')",
                field_sql(f),
                MAX_GROUP_VALUE + 1
            )
        };
        fields.push(format!("{value} AS g{i}"));
        keys.push(format!("g{i}"));
    }
    let mut args = vec![];
    let condition = q.filter.sql(id, q.origin, q.until, &mut args)?;
    let group = keys.join(",");
    let sql = format!(
        "SELECT {group},CAST(count(*) AS BIGINT),CAST(sum(line_bytes) AS BIGINT) FROM (SELECT {} FROM log_records WHERE {condition} LIMIT {}) AS matched GROUP BY {group} LIMIT {}",
        fields.join(","),
        q.input_limit,
        MAX_CELLS + 1
    );
    let mut statement = db.prepare(&sql)?;
    let mut rows = statement.query(telemetry::params_from_iter(args))?;
    let mut out = vec![];
    let mut remaining = MAX_BYTES;
    while let Some(row) = rows.next()? {
        let n = q.group_by.len();
        let mut values = Vec::with_capacity(n);
        for i in 0..n {
            let v: String = row.get(1 + i)?;
            if v.len() > MAX_GROUP_VALUE {
                return Ok(None);
            }
            remaining -= v.len() as i64 + 16;
            values.push(v);
        }
        if remaining < 0 {
            return Ok(None);
        }
        out.push(CountRow {
            bucket: row.get(0)?,
            values,
            count: row.get(n + 1)?,
            bytes: row.get(n + 2)?,
        });
    }
    Ok(Some(out))
}

pub(super) fn count_label(f: &Field, v: String) -> String {
    match f {
        Field::Service if v.is_empty() => UNKNOWN_SERVICE.into(),
        Field::Level => LEVELS[v
            .parse::<usize>()
            .ok()
            .filter(|&c| c < LEVELS.len())
            .unwrap_or(0)]
        .into(),
        _ => v,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn literal_alternatives() {
        assert_eq!(
            set_matches("api|web"),
            Some(vec!["api".into(), "web".into()])
        );
        assert_eq!(set_matches(r"a\.b"), Some(vec!["a.b".into()]));
        assert_eq!(set_matches("a.*"), None);
        assert_eq!(set_matches(r"\d"), None);
    }

    #[test]
    fn sql_fields() {
        assert_eq!(sql_field("service_name"), Some(Field::Service));
        assert_eq!(sql_field("region"), Some(Field::Attribute("region".into())));
        assert_eq!(sql_field("host_name"), None);
        assert_eq!(sql_field("9x"), None);
    }
}
