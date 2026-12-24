//! Which log records a request is about.

use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, de::IgnoredAny};
use serde_json::json;

use crate::{
    account::Project,
    app::App,
    error::{Result, err, validation},
    spans::valid_trace,
    telemetry,
    time::stamp,
};

/// The longest range whose bodies are searched without another filter: a day, and what a dashboard
/// that rounds its range adds.
const UNFILTERED_SEARCH: TimeDelta = TimeDelta::minutes(24 * 60 + 5);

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
    scope_name: String,
    #[serde(default)]
    trace_id: String,
    #[serde(default)]
    span_id: String,
    /// Whether to read the trace in every project of the organization.
    #[serde(default)]
    whole_trace: bool,
    #[serde(default)]
    min_severity: u8,
    /// The whole body of a record.
    #[serde(default)]
    body: String,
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
        let trace = self.trace()?;
        self.check_search()?;
        if trace.is_empty() {
            return Err(err(400, "wholeTrace requires a traceId"));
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
        let trace = self.trace()?;
        self.check_search()?;
        let marks = vec!["?"; projects.len()].join(",");
        let mut args = projects;
        let mut sql = format!("project_id IN ({marks}) AND timestamp>=? AND timestamp<=?");
        args.extend([stamp(self.from_date), stamp(self.to_date)]);
        if self.min_severity > 0 {
            sql += " AND severity_number>=?";
            args.push(self.min_severity.to_string());
        }
        for (column, wanted) in [
            ("service_name", &self.service_name),
            ("scope_name", &self.scope_name),
            ("trace_id", &trace),
            ("span_id", &self.span_id),
            ("body", &self.body),
        ] {
            if !wanted.is_empty() {
                sql += &format!(" AND {column}=?");
                args.push(wanted.clone());
            }
        }
        for filter in &self.attribute_filters {
            filter.add_to(&mut sql, &mut args);
        }
        // A trace is already selected exactly.
        if !self.search.is_empty() && !(self.search_type == "trace" && !trace.is_empty()) {
            let (test, search) = self.search();
            sql += &test;
            args.push(search);
        }
        Ok((sql, args))
    }

    /// The trace asked for, in the spelling it is stored in.
    fn trace(&self) -> Result<String> {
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
        let trace = self.trace_id.trim().replace('-', "").to_lowercase();
        if self.has_trace() && !valid_trace(&trace) {
            return Err(err(400, "invalid traceId"));
        }
        Ok(trace)
    }

    /// No index helps to search bodies, so a long range has to be narrowed by something else.
    fn check_search(&self) -> Result<()> {
        let texts = [
            &self.service_name,
            &self.trace_id,
            &self.span_id,
            &self.scope_name,
            &self.body,
        ];
        let filtered = self.min_severity > 0
            || !self.attribute_filters.is_empty()
            || texts.iter().any(|text| !text.is_empty());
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
