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

use super::{
    row::{START, SpanRow, winning},
    valid_trace,
};
use crate::{
    account::Project,
    app::App,
    charts::{self, Chart, Distribution, Measure, Series},
    details::graph::over_limit,
    error::{Error, Result, validation},
    http::{
        extract::Body,
        page::{Page, Paginated},
    },
    monitoring, stamp,
    telemetry::{self, params_from_iter},
};

const PATIENCE: Duration = Duration::from_secs(20);
const MAX_RANGE: TimeDelta = TimeDelta::minutes(31 * 24 * 60 + 5);
const MAX_FILTERS: usize = 10;
const MAX_KEY: usize = 256;
const MAX_SERVICES: usize = 100;

/// What one search or chart may hold in ClickHouse's memory.
const SETTINGS: &str = if cfg!(feature = "pgch") {
    " SETTINGS max_memory_usage=1073741824"
} else {
    ""
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ListRequest {
    #[serde(flatten)]
    selection: Selection,
    #[serde(default)]
    order_by: String,
    pagination: Page,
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
    name: String,
    trace_id: String,
    kind: Option<i32>,
    status: Option<i32>,
    min_duration_ms: f64,
    max_duration_ms: f64,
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

#[derive(Serialize)]
pub struct Found {
    #[serde(flatten)]
    page: Paginated<SpanRow>,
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
) -> Result<Json<Found>> {
    let page = request.pagination.check()?;
    let Spans { sql, args, .. } = request.selection.spans(&project)?;
    let order = match request.order_by.as_str() {
        "duration desc" => format!("duration DESC,{START} DESC"),
        "duration asc" => format!("duration,{START} DESC"),
        "start_time asc" => format!("{START},span_id"),
        _ => format!("{START} DESC,span_id DESC"),
    };
    let until = Instant::now() + PATIENCE;
    let db = app.view(Some(until))?;
    let _failing = monitoring::error_context("error searching spans");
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
        .map_err(|error| unread(error, until))?;
    let read = || {
        db.prepare(&format!(
            "SELECT * FROM {sql} ORDER BY {order},trace_id,span_id LIMIT {} OFFSET {}{SETTINGS}",
            page.size(),
            page.offset()
        ))?
        .query_map(params_from_iter(&args), SpanRow::read)?
        .collect::<telemetry::Result<_>>()
    };
    let data = read().map_err(|error| unread(error, until))?;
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
    Ok(Json(Found {
        page: Paginated {
            data,
            pagination: page.of(count),
        },
        services,
    }))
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
    let _failing = monitoring::error_context("error charting spans");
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
    let _failing = monitoring::error_context("error charting spans");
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
        failed: &|error| unread(error, until),
    })
}

/// A read the store gave up on asks for a narrower search instead of failing.
fn unread(error: telemetry::Error, until: Instant) -> Error {
    let slow = Instant::now() >= until || over_limit(&error.to_string());
    monitoring::attr("spans.read_limit_hit", &slow.to_string());
    if slow {
        validation("The search took too long. Narrow the time range or add a filter.")
    } else {
        error.into()
    }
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
        let trace = self.trace_id.trim().replace('-', "").to_lowercase();
        if !trace.is_empty() && !valid_trace(&trace) {
            return Err(validation("A trace ID is 32 hexadecimal characters."));
        }
        let known_kind = self.kind.is_none_or(|kind| (0..=5).contains(&kind));
        let known_status = self.status.is_none_or(|status| (0..=2).contains(&status));
        if !known_kind || !known_status {
            return Err(validation("Unknown span kind or status."));
        }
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
        if !trace.is_empty() {
            scope += " AND trace_id=?";
            args.push(trace);
        }
        let mut sql = winning(&scope);
        for (column, wanted) in [("span_kind", self.kind), ("status_code", self.status)] {
            if let Some(wanted) = wanted {
                sql += &format!(" AND {column}=?");
                args.push(wanted.to_string());
            }
        }
        if !self.service_name.is_empty() {
            sql += " AND service_name=?";
            args.push(self.service_name.clone());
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
        let filters = self.filters().count();
        monitoring::attr("spans.attribute_filter_count", &filters.to_string());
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
