//! The span explorer: a project's spans by name, service, duration and attributes, listed or
//! charted.

use std::{
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{Json, extract::State};
use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, Serialize};
use serde_json::json;

use super::unread;
use crate::{
    app::App,
    controllers::filters::{check_count, suggestions},
    db::telemetry::{self, over_limit, params_from_iter},
    error::{Result, validation},
    middleware::extract::Body,
    models::{
        chart::{Distribution, Series},
        filter::{FieldFilter, Listing, Operator, Suggest},
        page::{Page, Paginated},
        project::Project,
        span::{Span, stored_trace, valid_trace},
    },
    monitoring,
    repositories::telemetry::{
        charts::{self, Chart, Measure},
        fields,
        spans::{self, SETTINGS, START, winning},
        suggestions::Source,
    },
    time::stamp,
};

const PATIENCE: Duration = Duration::from_secs(20);
const MAX_RANGE: TimeDelta = TimeDelta::minutes(31 * 24 * 60 + 5);
const MAX_FILTERS: usize = 10;
const MAX_KEY: usize = 256;
const MAX_SERVICES: usize = 100;

const TOO_SLOW: &str = "The search took too long. Narrow the time range or add a filter.";

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ListRequest {
    #[serde(flatten)]
    selection: Selection,
    #[serde(default)]
    order_by: String,
    pagination: Page,
    suggest: Option<Suggest>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SeriesRequest {
    #[serde(flatten)]
    selection: Selection,
    /// The attribute to chart, or the duration when it is empty.
    #[serde(default)]
    attribute: String,
    #[serde(default)]
    max_buckets: i64,
}

#[derive(Deserialize)]
pub struct DistributionRequest {
    #[serde(flatten)]
    selection: Selection,
    #[serde(default)]
    attribute: String,
    #[serde(default)]
    bins: i64,
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Selection {
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
    service_name: String,
    service_op: Operator,
    name: String,
    trace_id: String,
    trace_id_op: Operator,
    kind: Option<i32>,
    kind_op: Operator,
    status: Option<i32>,
    status_op: Operator,
    min_duration_ms: f64,
    max_duration_ms: f64,
    field_filters: Vec<FieldFilter>,
    attribute_filters: Vec<Filter>,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Filter {
    key: String,
    value: String,
    exclude: bool,
    contains: bool,
    exists: bool,
}

/// What a column of `spans_v2` has to be.
struct Condition {
    column: &'static str,
    operator: Operator,
    value: String,
}

#[derive(Serialize)]
pub struct Found {
    #[serde(flatten)]
    page: Paginated<Span>,
    /// The services of the whole range, for the filter that picks one.
    services: Vec<String>,
}

/// The spans a request selects.
struct Spans {
    from: DateTime<Utc>,
    to: DateTime<Utc>,
    /// The end of a SELECT and what it binds: project, from and to come first.
    sql: String,
    args: Vec<String>,
}

pub fn list(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<ListRequest>,
) -> Result<Json<Listing<Found>>> {
    let page = request.pagination.check()?;
    let Spans {
        from,
        to,
        sql,
        args,
    } = request.selection.spans(&project)?;
    if let Some(suggest) = &request.suggest {
        let source = Source {
            from: format!("FROM {sql}"),
            args,
            fields: &[("service", "service_name"), ("traceId", "trace_id")],
            attributes: &[("span_attributes", "")],
        };
        let suggestions = suggestions(&app, suggest, (from, to), source)?;
        return Ok(Json(Listing::Suggestions(suggestions)));
    }
    let order = match request.order_by.as_str() {
        "duration desc" => format!("duration DESC,{START} DESC"),
        "duration asc" => format!("duration,{START} DESC"),
        "start_time asc" => format!("{START},span_id"),
        _ => format!("{START} DESC,span_id DESC"),
    };
    let until = Instant::now() + PATIENCE;
    let db = app.view(Some(until))?;
    let searching = monitoring::span("searching spans");
    request.selection.trace();
    monitoring::attr("spans.order_by", &request.order_by);
    monitoring::attr("spans.page", &page.number().to_string());
    monitoring::attr("spans.page_size", &page.size().to_string());
    let count: usize = db
        .query_row(
            &format!("SELECT count(*) FROM {sql}{SETTINGS}"),
            params_from_iter(&args),
            |row| row.get(0),
        )
        .map_err(|error| unread(error, until, TOO_SLOW))?;
    let read = || {
        db.prepare(&format!(
            "SELECT * FROM {sql} ORDER BY {order},trace_id,span_id LIMIT {} OFFSET {}{SETTINGS}",
            page.size(),
            page.offset()
        ))?
        .query_map(params_from_iter(&args), spans::read)?
        .collect::<telemetry::Result<_>>()
    };
    let data = read().map_err(|error| unread(error, until, TOO_SLOW))?;
    monitoring::attr("spans.total", &count.to_string());
    drop(searching);
    let services = services(&db, &args[..3]).unwrap_or_else(|error| {
        // The page can do without the names its filter offers.
        let error = error.to_string();
        if Instant::now() < until && !over_limit(&error) {
            monitoring::capture_error("error listing span services", &error);
        }
        vec![]
    });
    Ok(Json(Listing::Rows(Found {
        page: Paginated {
            data,
            pagination: page.of(count),
        },
        services,
    })))
}

fn services(db: &telemetry::Connection, range: &[String]) -> telemetry::Result<Vec<String>> {
    db.prepare(&format!(
        "SELECT service_name FROM spans_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ?
        AND service_name<>'' GROUP BY service_name ORDER BY count(*) DESC LIMIT {MAX_SERVICES}"
    ))?
    .query_map(params_from_iter(range), |row| row.get(0))?
    .collect()
}

pub fn series(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<SeriesRequest>,
) -> Result<Json<Series>> {
    let spans = request.selection.spans(&project)?;
    let (from, to, max) = (spans.from, spans.to, request.max_buckets);
    let step = charts::interval(from, to, max).to_string();
    let _charting = monitoring::span("charting spans");
    request.selection.trace();
    monitoring::attr("spans.chart_step_seconds", &step);
    chart(&app, spans, request.attribute, |chart| {
        chart.series(from, to, max)
    })
    .map(Json)
}

pub fn distribution(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<DistributionRequest>,
) -> Result<Json<Distribution>> {
    let spans = request.selection.spans(&project)?;
    let _charting = monitoring::span("charting span distribution");
    request.selection.trace();
    chart(&app, spans, request.attribute, |chart| {
        chart.distribution(request.bins)
    })
    .map(Json)
}

fn chart<T>(
    app: &App,
    spans: Spans,
    attribute: String,
    read: impl FnOnce(Chart) -> Result<T>,
) -> Result<T> {
    let charts_attribute = !attribute.is_empty();
    monitoring::attr("spans.chart_attribute", &charts_attribute.to_string());
    let measure = if charts_attribute {
        check_key(&attribute)?;
        Measure::Attribute {
            column: "span_attributes",
            key: attribute,
        }
    } else {
        Measure::Duration
    };
    let until = Instant::now() + PATIENCE;
    read(Chart {
        db: &*app.view(Some(until))?,
        source: spans.sql,
        args: spans.args,
        time: "recorded_at",
        measure,
        settings: SETTINGS,
        failed: &|error| unread(error, until, TOO_SLOW),
    })
}

fn check_key(key: &str) -> Result<()> {
    if key.len() > MAX_KEY || key.contains(['"', '\\']) {
        return Err(validation(
            "Attribute keys cannot contain quotes or backslashes.",
        ));
    }
    Ok(())
}

impl Selection {
    fn spans(&self, project: &Project) -> Result<Spans> {
        let (from, to) = self.range()?;
        let conditions = self.conditions()?;
        if self.attribute_filters.len() > MAX_FILTERS {
            return Err(validation("Too many attribute filters."));
        }
        let (shortest, longest) = (self.min_duration_ms, self.max_duration_ms);
        let fits = |millis: f64| millis >= 0. && millis * 1e6 < i64::MAX as f64;
        if !fits(shortest) || !fits(longest) {
            return Err(validation(
                "Duration limits must be non-negative and fit within 292 years.",
            ));
        }
        if longest > 0. && longest < shortest {
            return Err(validation(
                "The maximum duration must be at least the minimum duration.",
            ));
        }

        let mut scope = "project_id=? AND recorded_at BETWEEN ? AND ?".to_owned();
        let mut args = vec![project.id.clone(), stamp(from), stamp(to)];
        // All rows of a span have its trace, so the ones of others need no comparing.
        let (traces, others): (Vec<_>, Vec<_>) = conditions
            .into_iter()
            .partition(|condition| condition.column == "trace_id");
        for condition in traces {
            condition.add_to(&mut scope, &mut args);
        }
        let mut sql = winning(&scope);
        for condition in others {
            condition.add_to(&mut sql, &mut args);
        }
        if !self.name.is_empty() {
            sql += " AND instr(lower(name),lower(?))>0";
            args.push(self.name.clone());
        }
        for (compared, limit) in [(">=", shortest), ("<=", longest)] {
            if limit > 0. {
                sql += &format!(" AND duration{compared}?");
                args.push(((limit * 1e6) as i64).to_string());
            }
        }
        for filter in self.filters() {
            filter.add_to(&mut sql, &mut args)?;
        }
        Ok(Spans {
            from,
            to,
            sql,
            args,
        })
    }

    /// What the request asks of the built-in fields.
    fn conditions(&self) -> Result<Vec<Condition>> {
        let number = |wanted: Option<i32>| wanted.map(|wanted| wanted.to_string());
        let mut conditions = Vec::new();
        for (field, operator, value) in [
            ("traceId", self.trace_id_op, self.trace_id.trim().to_owned()),
            ("kind", self.kind_op, number(self.kind).unwrap_or_default()),
            (
                "status",
                self.status_op,
                number(self.status).unwrap_or_default(),
            ),
            ("serviceName", self.service_op, self.service_name.clone()),
        ] {
            if !value.is_empty() || operator != Operator::Unset {
                let condition = Condition::new(field, operator, &value)?;
                conditions
                    .push(condition.ok_or_else(|| validation("Invalid span field operator."))?);
            }
        }
        check_count(&self.field_filters)?;
        for filter in &self.field_filters {
            let condition = Condition::new(&filter.field, filter.op, &filter.value)?;
            conditions.push(condition.ok_or_else(|| validation("Invalid span field filter."))?);
        }
        Ok(conditions)
    }

    fn range(&self) -> Result<(DateTime<Utc>, DateTime<Utc>)> {
        let Some((from, to)) = self.from_date.zip(self.to_date) else {
            return Err(validation("A time range is required."));
        };
        if to < from {
            return Err(validation("The time range ends before it starts."));
        }
        if to - from > MAX_RANGE {
            return Err(validation(
                "Span search covers at most 31 days. Narrow the time range.",
            ));
        }
        Ok((from, to))
    }

    fn filters(&self) -> impl Iterator<Item = &Filter> {
        self.attribute_filters
            .iter()
            .filter(|filter| !filter.key.is_empty())
    }

    /// Notes the range and which filters narrowed it on the current span, never their values.
    fn trace(&self) {
        let seconds = self.from_date.zip(self.to_date).map_or(0., |(from, to)| {
            (to - from).num_milliseconds() as f64 / 1000.
        });
        monitoring::attr("spans.range_seconds", &format!("{seconds:.0}"));
        for (name, used) in [
            ("spans.name_filter", !self.name.is_empty()),
            ("spans.service_filter", !self.service_name.is_empty()),
            ("spans.trace_filter", !self.trace_id.trim().is_empty()),
            ("spans.kind_filter", self.kind.is_some()),
            ("spans.status_filter", self.status.is_some()),
            (
                "spans.duration_filter",
                self.min_duration_ms > 0. || self.max_duration_ms > 0.,
            ),
        ] {
            monitoring::attr(name, &used.to_string());
        }
        for (name, count) in [
            ("spans.field_filter_count", self.field_filters.len()),
            ("spans.attribute_filter_count", self.filters().count()),
        ] {
            monitoring::attr(name, &count.to_string());
        }
    }
}

impl Condition {
    /// The condition on `field`, unless spans have no such field or it cannot be compared so.
    fn new(field: &str, operator: Operator, value: &str) -> Result<Option<Self>> {
        let (column, searchable) = match field {
            "serviceName" => ("service_name", true),
            "traceId" => ("trace_id", false),
            "kind" => ("span_kind", false),
            "status" => ("status_code", false),
            _ => return Ok(None),
        };
        if value.is_empty() || !operator.takes(value, searchable) {
            return Ok(None);
        }
        let number = |highest| {
            let number = value.parse().ok();
            number
                .filter(|number| (0..=highest).contains(number))
                .map(|number: i32| number.to_string())
                .ok_or_else(|| validation("Unknown span kind or status."))
        };
        let value = match column {
            "trace_id" => Some(stored_trace(value))
                .filter(|trace| valid_trace(trace))
                .ok_or_else(|| validation("A trace ID is 32 hexadecimal characters."))?,
            "span_kind" => number(5)?,
            "status_code" => number(2)?,
            _ => value.to_owned(),
        };
        Ok(Some(Self {
            column,
            operator,
            value,
        }))
    }

    fn add_to(self, sql: &mut String, args: &mut Vec<String>) {
        *sql += &format!(" AND {}", fields::test(self.column, self.operator));
        args.push(self.value);
    }
}

impl Filter {
    fn add_to(&self, sql: &mut String, args: &mut Vec<String>) -> Result<()> {
        const COLUMN: &str = "span_attributes";
        check_key(&self.key)?;
        if !self.exists && self.value.is_empty() {
            return Err(validation(
                "An attribute filter needs a value. To find spans without an attribute, filter on the key not existing.",
            ));
        }
        args.push(format!("$.{}", json!(self.key)));
        let value = telemetry::json_value(COLUMN);
        let test = if self.exists {
            telemetry::json_has(COLUMN)
        } else {
            args.push(self.value.clone());
            if self.contains {
                format!("instr(lower(coalesce({value},'')),lower(?))>0")
            } else {
                format!("coalesce({value},'')=?")
            }
        };
        let not = if self.exclude { "NOT " } else { "" };
        *sql += &format!(" AND {not}({test})");
        Ok(())
    }
}
