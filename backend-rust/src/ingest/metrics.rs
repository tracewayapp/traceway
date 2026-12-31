//! The metrics of servers: points as they come, and distributions summed up by the minute.

use std::cell::Cell;

use opentelemetry_proto::tonic::metrics::v1::AggregationTemporality;

use super::{
    attributes::{Orders, attrs, otel_nanos, string_attr, tags},
    registry::Names,
};
use crate::{
    app::App,
    db::telemetry::{Common, Field, Map, Target, Transaction, Underway},
    error::Result,
    histograms::{Batch, Cache, Sample},
    models::{
        histogram::Histogram,
        otlp::{
            Data, ExponentialHistogram, Histogram as Explicit, KeyValue, Metric, MetricsRequest,
            Number, NumberDataPoint, ResourceMetrics,
        },
    },
    repositories::telemetry::metric_points,
    unwind::Lock,
};

/// The attributes of a resource that tell its series apart, or that infrastructure is grouped by.
/// The others would only multiply the series.
const RESOURCE_TAGS: [&str; 21] = [
    "host.name",
    "host.id",
    "host.arch",
    "os.type",
    "os.description",
    "cloud.provider",
    "cloud.region",
    "cloud.availability_zone",
    "process.pid",
    "process.executable.name",
    "process.command_line",
    "process.owner",
    "container.name",
    "container.image.name",
    "k8s.pod.name",
    "k8s.namespace.name",
    "k8s.node.name",
    "k8s.deployment.name",
    "k8s.container.name",
    "k8s.cluster.name",
    "postgresql.database.name",
];

/// How many points `batch` holds.
pub fn points(batch: &MetricsRequest) -> usize {
    let resources = batch.resource_metrics.iter();
    let metrics = resources
        .flat_map(|resource| &resource.scope_metrics)
        .flat_map(|scope| &scope.metrics);
    metrics
        .map(|metric| match &metric.data {
            Some(Data::Gauge(gauge)) => gauge.data_points.len(),
            Some(Data::Sum(sum)) => sum.data_points.len(),
            Some(Data::Histogram(histogram)) => histogram.data_points.len(),
            Some(Data::ExponentialHistogram(histogram)) => histogram.data_points.len(),
            Some(Data::Summary(summary)) => summary.data_points.len(),
            None => 0,
        })
        .sum()
}

/// Writes the points of `batch`, which are stored once what this returns is done.
pub fn store(app: &App, project: &str, batch: &MetricsRequest) -> Result<Underway> {
    const TABLES: [&str; 2] = ["metric_points", "metric_histograms"];
    let in_order = has_cumulative_distributions(batch);
    let import = |target: Target, cache: Option<&Cache>| -> Result<_> {
        let mut rows = Rows {
            project,
            common: Common::new(vec![Field::Text(project)]),
            cache,
            points: metric_points::Writer::new(target),
            histograms: Batch::default(),
            names: Names::default(),
        };
        for resource in &batch.resource_metrics {
            rows.resource(resource)?;
        }
        rows.points.finish()?;
        rows.histograms.store(target, project)?;
        Ok((rows.histograms, rows.names))
    };
    if !in_order {
        let ((_, names), stored) = app.append_later(&TABLES, |target| import(target, None))?;
        if names.are_registered(app, project) {
            return Ok(stored);
        }
        stored.wait()?;
        names.register(app, project);
        return Ok(Underway::default());
    }
    // The next upload of a cumulative series is differenced against this one, so it is remembered before
    // the write, which may take a while, and forgotten again if the write fails.
    let remembered = Cell::new(None);
    let remember = |transaction: &Transaction| {
        let mut cache = app.histograms.guard();
        let (histograms, names) = import(transaction.into(), Some(&cache))?;
        remembered.set(Some(histograms.commit(&mut cache)));
        Ok(names)
    };
    let forget = || {
        if let Some(undo) = remembered.take() {
            undo.revert(&mut app.histograms.guard());
        }
    };
    let names = app.write_or(&TABLES, remember, forget)?;
    names.register(app, project);
    Ok(Underway::default())
}

/// Whether `batch` has distributions that are stored as what was added since the upload before.
fn has_cumulative_distributions(batch: &MetricsRequest) -> bool {
    let scopes = batch.resource_metrics.iter().flat_map(|r| &r.scope_metrics);
    let mut metrics = scopes.flat_map(|scope| &scope.metrics);
    metrics.any(|metric| match &metric.data {
        Some(Data::Histogram(histogram)) => is_cumulative(histogram.aggregation_temporality),
        Some(Data::ExponentialHistogram(histogram)) => {
            is_cumulative(histogram.aggregation_temporality)
        }
        _ => false,
    })
}

struct Rows<'a, 'db> {
    project: &'a str,
    /// The same for the first column of all points.
    common: Common<'a>,
    cache: Option<&'db Cache>,
    points: metric_points::Writer<'db>,
    histograms: Batch,
    names: Names<'a>,
}

/// What identifies the source of a metric: its service and the allowed attributes of its resource.
struct Origin<'a> {
    service: &'a str,
    tags: Map<'a>,
}

impl<'a> Origin<'a> {
    fn of(resource: &[KeyValue<'a>]) -> Self {
        let mut tags = attrs(resource);
        tags.retain(|key, value| RESOURCE_TAGS.contains(&key) && !value.is_empty());
        Self {
            service: string_attr(resource, "service.name"),
            tags,
        }
    }
}

/// The tags of the points of a source, one point after the other.
struct Tags<'a> {
    origin: &'a Origin<'a>,
    orders: Orders<'a>,
    last: Map<'a>,
}

impl<'a> Tags<'a> {
    fn new(origin: &'a Origin<'a>) -> Self {
        Self {
            origin,
            orders: Orders::of_points(&origin.tags, origin.service),
            last: Map::default(),
        }
    }

    fn of(&mut self, point: &[KeyValue<'a>]) -> &Map<'a> {
        if !self.orders.sort(point, &mut self.last) {
            self.last = tags(&self.origin.tags, point, self.origin.service);
        }
        &self.last
    }
}

impl<'a> Rows<'a, '_> {
    fn resource(&mut self, resource: &'a ResourceMetrics<'a>) -> Result<()> {
        let about = resource.resource.as_ref();
        let origin = Origin::of(about.map(|about| &*about.attributes).unwrap_or_default());
        let mut tags = Tags::new(&origin);
        let mut metrics = resource
            .scope_metrics
            .iter()
            .flat_map(|scope| &scope.metrics);
        metrics.try_for_each(|metric| self.metric(&mut tags, metric))
    }

    fn metric<'t>(&mut self, tags: &mut Tags<'t>, metric: &'a Metric<'a>) -> Result<()>
    where
        'a: 't,
    {
        let Metric {
            name, unit, data, ..
        } = metric;
        match data {
            Some(Data::Gauge(gauge)) => {
                self.names.see(*name, "gauge", unit);
                self.numbers(tags, name, &gauge.data_points)
            }
            Some(Data::Sum(sum)) => {
                let kind = if sum.is_monotonic { "counter" } else { "gauge" };
                self.names.see(*name, kind, unit);
                self.numbers(tags, name, &sum.data_points)
            }
            Some(Data::Histogram(histogram)) => {
                self.names.see(*name, "histogram", unit);
                self.explicit(tags, name, unit, histogram)
            }
            Some(Data::ExponentialHistogram(histogram)) => {
                self.names.see(*name, "histogram", unit);
                self.exponential(tags, name, histogram);
                Ok(())
            }
            Some(Data::Summary(_)) | None => Ok(()),
        }
    }

    fn numbers<'t>(
        &mut self,
        tags: &mut Tags<'t>,
        name: &str,
        points: &[NumberDataPoint<'t>],
    ) -> Result<()> {
        for point in points {
            let value = match point.value {
                Some(Number::AsInt(value)) => value as f64,
                Some(Number::AsDouble(value)) => value,
                None => 0.0,
            };
            if value.is_finite() {
                let tags = tags.of(&point.attributes);
                self.point(name, value, tags, point.time_unix_nano)?;
            }
        }
        Ok(())
    }

    fn point(&mut self, name: &str, value: f64, tags: &Map, at: u64) -> Result<()> {
        self.points
            .add_among(&self.common, name, value, tags, otel_nanos(at))
    }

    /// Its average and its count are metrics of their own besides.
    fn explicit<'t>(
        &mut self,
        tags: &mut Tags<'t>,
        name: &str,
        unit: &'a str,
        histogram: &Explicit<'t>,
    ) -> Result<()> {
        let average = format!("{name}.avg");
        let count = format!("{name}.count");
        self.names.see(average.clone(), "gauge", unit);
        self.names.see(count.clone(), "counter", "count");
        let cumulative = is_cumulative(histogram.aggregation_temporality);
        for point in &histogram.data_points {
            let tags = tags.of(&point.attributes);
            let at = point.time_unix_nano;
            if point.count > 0
                && let Some(sum) = point.sum.filter(|sum| sum.is_finite())
            {
                self.point(&average, sum / point.count as f64, tags, at)?;
            }
            self.point(&count, point.count as f64, tags, at)?;
            self.distribution(name, tags, at, cumulative, Histogram::explicit(point));
        }
        Ok(())
    }

    fn exponential<'t>(
        &mut self,
        tags: &mut Tags<'t>,
        name: &str,
        histogram: &ExponentialHistogram<'t>,
    ) {
        let cumulative = is_cumulative(histogram.aggregation_temporality);
        for point in &histogram.data_points {
            let tags = tags.of(&point.attributes);
            let at = point.time_unix_nano;
            self.distribution(name, tags, at, cumulative, Histogram::exponential(point));
        }
    }

    fn distribution(
        &mut self,
        name: &str,
        tags: &Map,
        time: u64,
        cumulative: bool,
        histogram: Histogram,
    ) {
        let sample = Sample {
            project: self.project,
            name,
            tags: &tags.to_fields(),
            time,
            cumulative,
        };
        self.histograms.add(self.cache, sample, histogram);
    }
}

/// Whether each point counts from the start of the process, and not from the point before.
fn is_cumulative(temporality: i32) -> bool {
    temporality != AggregationTemporality::Delta as i32
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::otlp::{Gauge, ScopeMetrics, Sum};

    #[test]
    fn only_cumulative_distributions_depend_on_the_upload_before() {
        let depends = |data: Vec<Data>| {
            let metric = |data| Metric {
                data: Some(data),
                ..Metric::default()
            };
            has_cumulative_distributions(&MetricsRequest {
                resource_metrics: vec![ResourceMetrics {
                    scope_metrics: vec![ScopeMetrics {
                        metrics: data.into_iter().map(metric).collect(),
                        ..ScopeMetrics::default()
                    }],
                    ..ResourceMetrics::default()
                }],
            })
        };
        let gauge = || Data::Gauge(Gauge::default());
        let explicit = |temporality: AggregationTemporality| {
            Data::Histogram(Explicit {
                aggregation_temporality: temporality.into(),
                ..Explicit::default()
            })
        };
        let exponential = |temporality: AggregationTemporality| {
            Data::ExponentialHistogram(ExponentialHistogram {
                aggregation_temporality: temporality.into(),
                ..ExponentialHistogram::default()
            })
        };
        // The increases of a counter are worked out when it is read.
        let counter = Data::Sum(Sum {
            aggregation_temporality: AggregationTemporality::Cumulative.into(),
            ..Sum::default()
        });
        let delta = AggregationTemporality::Delta;
        assert!(!depends(vec![
            gauge(),
            counter,
            explicit(delta),
            exponential(delta)
        ]));
        for temporality in [
            AggregationTemporality::Cumulative,
            AggregationTemporality::Unspecified,
        ] {
            assert!(depends(vec![gauge(), explicit(temporality)]));
            assert!(depends(vec![gauge(), exponential(temporality)]));
        }
    }
}
