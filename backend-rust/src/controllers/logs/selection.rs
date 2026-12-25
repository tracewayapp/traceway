//! Which log records a request is about.

use chrono::TimeDelta;

use crate::{
    app::App,
    controllers::filters::check_count,
    error::{Result, err, validation},
    models::{
        filter::Operator,
        log::{Condition, Selection},
        project::Project,
        span::{stored_trace, valid_trace},
    },
    repositories::{telemetry::logs::Records, transactional::projects},
};

/// The longest range whose bodies are searched without another filter: a day, and what a dashboard
/// that rounds its range adds.
const UNFILTERED_SEARCH: TimeDelta = TimeDelta::minutes(24 * 60 + 5);

const INVALID_OPERATOR: &str = "invalid log field operator";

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

    /// The records of the project, or of its organization for a whole trace.
    pub fn records(&self, app: &App, project: &Project) -> Result<Records> {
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
        let projects = projects::ids(&*app.read()?, project.org)?;
        self.records_of(projects)
    }

    /// `records` of these projects, whichever the request is about.
    pub fn records_of(&self, projects: Vec<String>) -> Result<Records> {
        let conditions = self.conditions()?;
        self.check_search(&conditions)?;
        Ok(Records::new(self, conditions, projects))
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
