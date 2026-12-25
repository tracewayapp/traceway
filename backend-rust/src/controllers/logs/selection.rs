//! Which log records a request is about.

use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, de::IgnoredAny};
use serde_json::json;

use crate::{
    app::App,
    controllers::{
        filters::{FieldFilter, Operator, check_count},
        spans::{stored_trace, valid_trace},
    },
    db::telemetry,
    error::{Result, err, validation},
    models::project::Project,
    time::stamp,
};

/// The longest range whose bodies are searched without another filter: a day, and what a dashboard
/// that rounds its range adds.
const UNFILTERED_SEARCH: TimeDelta = TimeDelta::minutes(24 * 60 + 5);

const INVALID_OPERATOR: &str = "invalid log field operator";

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Selection {
    /// The beginning, when it is left out.
    #[serde(default)]
    pub from_date: DateTime<Utc>,
    pub to_date: DateTime<Utc>,
    #[serde(default)]
    service_name: String,
    #[serde(default)]
    service_op: Operator,
    #[serde(default)]
    scope_name: String,
    #[serde(default)]
    scope_op: Operator,
    #[serde(default)]
    trace_id: String,
    #[serde(default)]
    trace_id_op: Operator,
    #[serde(default)]
    span_id: String,
    #[serde(default)]
    span_id_op: Operator,
    /// Whether to read the trace in every project of the organization.
    #[serde(default)]
    whole_trace: bool,
    #[serde(default)]
    min_severity: u8,
    /// The whole body of a record.
    #[serde(default)]
    body: String,
    #[serde(default)]
    body_op: Operator,
    #[serde(default)]
    field_filters: Vec<FieldFilter>,
    #[serde(default)]
    attribute_filters: Vec<Filter>,
    #[serde(default)]
    search: String,
    #[serde(default)]
    search_type: String,
    #[serde(default)]
    distributed_trace_id: Option<IgnoredAny>,
    #[serde(default)]
    exclude_trace_id: Option<IgnoredAny>,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Filter {
    scope: String,
    key: String,
    value: String,
    exclude: bool,
    contains: bool,
    exists: bool,
}

/// What a column of `log_records` has to be.
struct Condition {
    column: &'static str,
    operator: Operator,
    value: String,
}

/// The column with the attributes of `scope`, unless there is no such scope.
pub fn attributes(scope: &str) -> Option<&'static str> {
    match scope {
        "resource" => Some("resource_attributes"),
        "scope" => Some("scope_attributes"),
        "log" => Some("log_attributes"),
        _ => None,
    }
}

impl Selection {
    /// Charts, unlike the list, refuse a range that ends before it starts.
    pub fn check_range(&self) -> Result<()> {
        if self.to_date < self.from_date {
            return Err(validation("toDate must not be before fromDate"));
        }
        Ok(())
    }

    pub fn range_seconds(&self) -> String {
        let range = self.to_date - self.from_date;
        format!("{:.0}", range.num_milliseconds() as f64 / 1000.)
    }

    pub fn filter_count(&self) -> String {
        self.attribute_filters.len().to_string()
    }

    pub fn has_trace(&self) -> bool {
        !self.trace_id.is_empty()
    }

    pub fn searches_body(&self) -> bool {
        !self.search.is_empty() && matches!(self.search_type.as_str(), "" | "body")
    }

    /// The test of `log_records` and what it binds.
    pub fn records(&self, app: &App, project: &Project) -> Result<(String, Vec<String>)> {
        if !self.whole_trace {
            return self.records_of(vec![project.id.clone()]);
        }
        self.check_search(&self.conditions()?)?;
        if !self.has_trace() {
            return Err(err(400, "wholeTrace requires a traceId"));
        }
        if !self.trace_id_op.is_exact() {
            return Err(err(400, INVALID_OPERATOR));
        }
        let projects = app
            .read()?
            .prepare("SELECT id FROM projects WHERE organization_id=?")?
            .query_map([project.org], |row| row.get(0))?
            .collect::<rusqlite::Result<_>>()?;
        self.records_of(projects)
    }

    /// `records` of these projects, whichever the request is about.
    pub fn records_of(&self, projects: Vec<String>) -> Result<(String, Vec<String>)> {
        let conditions = self.conditions()?;
        self.check_search(&conditions)?;
        let marks = vec!["?"; projects.len()].join(",");
        let mut args = projects;
        let mut sql = format!("project_id IN ({marks}) AND timestamp>=? AND timestamp<=?");
        args.extend([stamp(self.from_date), stamp(self.to_date)]);
        if self.min_severity > 0 {
            sql += " AND severity_number>=?";
            args.push(self.min_severity.to_string());
        }
        for condition in conditions {
            sql += &format!(" AND {}", condition.operator.test(condition.column));
            args.push(condition.value);
        }
        for filter in &self.attribute_filters {
            filter.add_to(&mut sql, &mut args);
        }
        let one_trace = self.has_trace() && self.trace_id_op.is_exact();
        if !self.search.is_empty() && !(self.search_type == "trace" && one_trace) {
            let (test, search) = self.search();
            sql += &test;
            args.push(search);
        }
        Ok((sql, args))
    }

    /// What the request asks of the built-in fields.
    fn conditions(&self) -> Result<Vec<Condition>> {
        self.check_retired()?;
        let mut conditions = Vec::new();
        for (field, operator, value) in [
            ("serviceName", self.service_op, &self.service_name),
            ("scopeName", self.scope_op, &self.scope_name),
            ("traceId", self.trace_id_op, &self.trace_id),
            ("spanId", self.span_id_op, &self.span_id),
            ("body", self.body_op, &self.body),
        ] {
            if value.is_empty() && operator == Operator::Unset {
                continue;
            }
            let condition =
                Condition::new(field, operator, value).ok_or_else(|| err(400, INVALID_OPERATOR))?;
            if condition.names_no_trace() {
                return Err(err(400, "invalid traceId"));
            }
            conditions.push(condition);
        }
        check_count(&self.field_filters)?;
        for filter in &self.field_filters {
            let condition = Condition::new(&filter.field, filter.op, &filter.value)
                .filter(|condition| !condition.names_no_trace())
                .ok_or_else(|| err(400, "invalid log field filter"))?;
            conditions.push(condition);
        }
        Ok(conditions)
    }

    fn check_retired(&self) -> Result<()> {
        for (key, used) in [
            ("distributedTraceId", &self.distributed_trace_id),
            ("excludeTraceId", &self.exclude_trace_id),
        ] {
            if used.is_some() {
                let message =
                    format!("{key} is no longer supported; use traceId to select one trace");
                return Err(err(400, &message));
            }
        }
        Ok(())
    }

    /// No index helps to search bodies, so a long range has to be narrowed by something else.
    fn check_search(&self, conditions: &[Condition]) -> Result<()> {
        let filtered = self.min_severity > 0
            || !self.attribute_filters.is_empty()
            || conditions
                .iter()
                .any(|condition| condition.operator.is_exact());
        let range = self.to_date - self.from_date;
        if self.searches_body() && !filtered && range > UNFILTERED_SEARCH {
            return Err(validation(
                "Body search over more than 24 hours requires a filter (service, severity, trace, or attribute). Narrow the time range or add a filter to continue.",
            ));
        }
        Ok(())
    }

    fn search(&self) -> (String, String) {
        let search = self.search.clone();
        let column = match self.search_type.as_str() {
            "trace" => return (" AND trace_id=?".into(), search),
            "service" => "service_name",
            _ => "body",
        };
        if !cfg!(feature = "pgch") {
            let test = format!(" AND instr(lower({column}),lower(?))>0");
            return (test, search);
        }
        // ClickHouse has an index of the words in a body.
        let is_word = search.bytes().all(|byte| byte.is_ascii_alphanumeric());
        if column == "body" && is_word {
            (" AND hasToken(body, ?)".into(), search)
        } else {
            let test = format!(" AND {column} ILIKE ?");
            (test, telemetry::like_pattern(&search))
        }
    }
}

impl Condition {
    /// The condition on `field`, unless records have no such field or it cannot be compared so.
    fn new(field: &str, operator: Operator, value: &str) -> Option<Self> {
        let (column, searchable) = match field {
            "serviceName" => ("service_name", true),
            "scopeName" => ("scope_name", true),
            "traceId" => ("trace_id", false),
            "spanId" => ("span_id", false),
            "body" => ("body", false),
            _ => return None,
        };
        if value.is_empty() || !operator.takes(value, searchable) {
            return None;
        }
        let value = if column == "trace_id" {
            stored_trace(value)
        } else {
            value.to_owned()
        };
        Some(Self {
            column,
            operator,
            value,
        })
    }

    fn names_no_trace(&self) -> bool {
        self.column == "trace_id" && !valid_trace(&self.value)
    }
}

impl Filter {
    fn add_to(&self, sql: &mut String, args: &mut Vec<String>) {
        let Some(column) = attributes(&self.scope).filter(|_| !self.key.is_empty()) else {
            return;
        };
        args.push(format!("$.{}", json!(self.key)));
        if self.exists {
            let not = if self.exclude { "NOT " } else { "" };
            *sql += &format!(" AND {not}{}", telemetry::json_has(column));
            return;
        }
        args.push(self.value.clone());
        let value = telemetry::json_value(column);
        let position = format!("instr(lower(coalesce({value},'')),lower(?))");
        *sql += &match (self.contains, self.exclude) {
            (true, false) => format!(" AND {position}>0"),
            (true, true) => format!(" AND {position}=0"),
            (false, false) => format!(" AND {value}=?"),
            (false, true) => format!(" AND coalesce({value},'')<>?"),
        };
    }
}
