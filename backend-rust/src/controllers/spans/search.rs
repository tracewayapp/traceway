//! The span explorer: a project's spans by name, service, duration and attributes, listed or
//! charted.

use std::{
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{Json, extract::State};
use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, Serialize};

use super::unread;
use crate::{
    app::App,
    controllers::filters::{check_count, suggestions},
    db::telemetry::over_limit,
    error::{Result, validation},
    middleware::extract::Body,
    models::{
        chart::{Distribution, Series},
        filter::{FieldFilter, Listing, Operator, Suggest},
        page::{Page, Paginated},
        project::Project,
        span::{Span, stored_trace, valid_trace},
        span_filter::{Condition, Field, SpanAttribute, SpanFilter},
    },
    monitoring,
    repositories::telemetry::{
        charts::{self, Chart, Measure},
        span_search::{self, Found},
        spans::SETTINGS,
        suggestions::Source,
    },
};

const PATIENCE: Duration = Duration::from_secs(20);
const MAX_RANGE: TimeDelta = TimeDelta::minutes(31 * 24 * 60 + 5);
const MAX_FILTERS: usize = 10;
const MAX_KEY: usize = 256;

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
    attribute_filters: Vec<SpanAttribute>,
}

#[derive(Serialize)]
pub struct Results {
    #[serde(flatten)]
    page: Paginated<Span>,
    /// The services of the whole range, for the filter that picks one.
    services: Vec<String>,
}

pub fn list(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<ListRequest>,
) -> Result<Json<Listing<Results>>> {
    let page = request.pagination.check()?;
    let filter = request.selection.filter(&project)?;
    let found = span_search::select(&filter);
    if let Some(suggest) = &request.suggest {
        let Found { sql, args } = found;
        let source = Source {
            from: format!("FROM {sql}"),
            args,
            fields: &[("service", "service_name"), ("traceId", "trace_id")],
            attributes: &[("span_attributes", "")],
        };
        let suggestions = suggestions(&app, suggest, (filter.from, filter.to), source)?;
        return Ok(Json(Listing::Suggestions(suggestions)));
    }
    let until = Instant::now() + PATIENCE;
    let db = app.view(Some(until))?;
    let searching = monitoring::span("searching spans");
    request.selection.trace();
    monitoring::attr("spans.order_by", &request.order_by);
    monitoring::attr("spans.page", &page.number().to_string());
    monitoring::attr("spans.page_size", &page.size().to_string());
    let count = span_search::count(&db, &found).map_err(|error| unread(error, until, TOO_SLOW))?;
    let data = span_search::list(&db, &found, &request.order_by, page)
        .map_err(|error| unread(error, until, TOO_SLOW))?;
    monitoring::attr("spans.total", &count.to_string());
    drop(searching);
    let services = span_search::services(&db, &found).unwrap_or_else(|error| {
        // The page can do without the names its filter offers.
        let error = error.to_string();
        if Instant::now() < until && !over_limit(&error) {
            monitoring::capture_error("error listing span services", &error);
        }
        vec![]
    });
    Ok(Json(Listing::Rows(Results {
        page: Paginated {
            data,
            pagination: page.of(count),
        },
        services,
    })))
}

pub fn series(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<SeriesRequest>,
) -> Result<Json<Series>> {
    let filter = request.selection.filter(&project)?;
    let (from, to, max) = (filter.from, filter.to, request.max_buckets);
    let step = charts::interval(from, to, max).to_string();
    let _charting = monitoring::span("charting spans");
    request.selection.trace();
    monitoring::attr("spans.chart_step_seconds", &step);
    chart(&app, &filter, request.attribute, |chart| {
        chart.series(from, to, max)
    })
    .map(Json)
}

pub fn distribution(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<DistributionRequest>,
) -> Result<Json<Distribution>> {
    let filter = request.selection.filter(&project)?;
    let _charting = monitoring::span("charting span distribution");
    request.selection.trace();
    chart(&app, &filter, request.attribute, |chart| {
        chart.distribution(request.bins)
    })
    .map(Json)
}

fn chart<T>(
    app: &App,
    filter: &SpanFilter,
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
    let found = span_search::select(filter);
    read(Chart {
        db: &*app.view(Some(until))?,
        source: found.sql,
        args: found.args,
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
    fn filter(&self, project: &Project) -> Result<SpanFilter> {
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
        for filter in self.filters() {
            check_filter(filter)?;
        }
        Ok(SpanFilter {
            project: project.id.clone(),
            from,
            to,
            conditions,
            name: self.name.clone(),
            shortest,
            longest,
            attributes: self.filters().cloned().collect(),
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
                let condition = condition(field, operator, &value)?;
                conditions
                    .push(condition.ok_or_else(|| validation("Invalid span field operator."))?);
            }
        }
        check_count(&self.field_filters)?;
        for filter in &self.field_filters {
            let condition = condition(&filter.field, filter.op, &filter.value)?;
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

    fn filters(&self) -> impl Iterator<Item = &SpanAttribute> {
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

/// The condition on `field`, unless spans have no such field or it cannot be compared so.
fn condition(field: &str, operator: Operator, value: &str) -> Result<Option<Condition>> {
    let (field, searchable) = match field {
        "serviceName" => (Field::Service, true),
        "traceId" => (Field::Trace, false),
        "kind" => (Field::Kind, false),
        "status" => (Field::Status, false),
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
    let value = match field {
        Field::Trace => Some(stored_trace(value))
            .filter(|trace| valid_trace(trace))
            .ok_or_else(|| validation("A trace ID is 32 hexadecimal characters."))?,
        Field::Kind => number(5)?,
        Field::Status => number(2)?,
        Field::Service => value.to_owned(),
    };
    Ok(Some(Condition {
        field,
        operator,
        value,
    }))
}

fn check_filter(filter: &SpanAttribute) -> Result<()> {
    check_key(&filter.key)?;
    if !filter.exists && filter.value.is_empty() {
        return Err(validation(
            "An attribute filter needs a value. To find spans without an attribute, filter on the key not existing.",
        ));
    }
    Ok(())
}
