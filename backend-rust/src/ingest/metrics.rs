//! The metrics of servers: points as they come, and distributions summed up by the minute.

use std::{cell::Cell, collections::BTreeMap};

use opentelemetry_proto::tonic::{
    collector::metrics::v1::ExportMetricsServiceRequest,
    common::v1::KeyValue,
    metrics::v1::{
        AggregationTemporality, ExponentialHistogram, Histogram as Explicit, Metric,
        NumberDataPoint, ResourceMetrics, metric::Data, number_data_point::Value,
    },
};

use super::{
    attributes::{attrs, otel_time, string_attr},
    registry::Names,
};
use crate::{
    app::App,
    db::telemetry::{Target, Transaction},
    error::Result,
    histograms::{Batch, Cache, Sample},
    models::histogram::Histogram,
    repositories::telemetry::metric_points,
    unwind::Lock,
};

type Tags = BTreeMap<String, String>;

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
pub fn points(batch: &ExportMetricsServiceRequest) -> usize {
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

pub fn store(app: &App, project: &str, batch: ExportMetricsServiceRequest) -> Result<()> {
    const TABLES: [&str; 2] = ["metric_points", "metric_histograms"];
    let in_order = has_cumulative_distributions(&batch);
    let import = |target: Target, cache: Option<&Cache>| -> Result<_> {
        let mut rows = Rows {
            project,
            cache,
            points: metric_points::Writer::new(target),
            histograms: Batch::default(),
            names: Names::default(),
        };
        for resource in batch.resource_metrics {
            rows.resource(resource)?;
        }
        rows.points.finish()?;
        rows.histograms.store(target, project)?;
        Ok((rows.histograms, rows.names))
    };
    if !in_order {
        let (_, names) = app.append(&TABLES, |target| import(target, None))?;
        names.register(app, project);
        return Ok(());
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
    Ok(())
}

/// Whether `batch` has distributions that are stored as what was added since the upload before.
fn has_cumulative_distributions(batch: &ExportMetricsServiceRequest) -> bool {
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
    cache: Option<&'a Cache>,
    points: metric_points::Writer<'db>,
    histograms: Batch,
    names: Names,
}

/// What identifies the source of a metric: its service and the allowed attributes of its resource.
struct Origin {
    service: String,
    tags: Tags,
}

impl Origin {
    fn of(resource: &[KeyValue]) -> Self {
        let mut tags = attrs(resource);
        tags.retain(|key, value| RESOURCE_TAGS.contains(&key.as_str()) && !value.is_empty());
        Self {
            service: string_attr(resource, "service.name").into(),
            tags,
        }
    }

    fn tags(&self, point: &[KeyValue]) -> Tags {
        let mut tags = self.tags.clone();
        tags.extend(attrs(point));
        if !self.service.is_empty() {
            tags.insert("server_name".into(), self.service.clone());
        }
        tags
    }
}

impl Rows<'_, '_> {
    fn resource(&mut self, resource: ResourceMetrics) -> Result<()> {
        let origin = Origin::of(&resource.resource.unwrap_or_default().attributes);
        let scopes = resource.scope_metrics.into_iter();
        for metric in scopes.flat_map(|scope| scope.metrics) {
            self.metric(&origin, metric)?;
        }
        Ok(())
    }

    fn metric(&mut self, origin: &Origin, metric: Metric) -> Result<()> {
        let Metric {
            name, unit, data, ..
        } = metric;
        match data {
            Some(Data::Gauge(gauge)) => {
                self.names.see(&name, "gauge", &unit);
                self.numbers(origin, &name, gauge.data_points)
            }
            Some(Data::Sum(sum)) => {
                let kind = if sum.is_monotonic { "counter" } else { "gauge" };
                self.names.see(&name, kind, &unit);
                self.numbers(origin, &name, sum.data_points)
            }
            Some(Data::Histogram(histogram)) => {
                self.names.see(&name, "histogram", &unit);
                self.explicit(origin, &name, &unit, histogram)
            }
            Some(Data::ExponentialHistogram(histogram)) => {
                self.names.see(&name, "histogram", &unit);
                self.exponential(origin, &name, histogram);
                Ok(())
            }
            Some(Data::Summary(_)) | None => Ok(()),
        }
    }

    fn numbers(&mut self, origin: &Origin, name: &str, points: Vec<NumberDataPoint>) -> Result<()> {
        for point in points {
            let value = match point.value {
                Some(Value::AsInt(value)) => value as f64,
                Some(Value::AsDouble(value)) => value,
                None => 0.0,
            };
            if value.is_finite() {
                let tags = origin.tags(&point.attributes);
                self.point(name, value, &tags, point.time_unix_nano)?;
            }
        }
        Ok(())
    }

    fn point(&mut self, name: &str, value: f64, tags: &Tags, at: u64) -> Result<()> {
        self.points
            .add(self.project, name, value, tags, otel_time(at))
    }

    /// Its average and its count are metrics of their own besides.
    fn explicit(
        &mut self,
        origin: &Origin,
        name: &str,
        unit: &str,
        histogram: Explicit,
    ) -> Result<()> {
        let average = format!("{name}.avg");
        let count = format!("{name}.count");
        self.names.see(&average, "gauge", unit);
        self.names.see(&count, "counter", "count");
        let cumulative = is_cumulative(histogram.aggregation_temporality);
        for point in histogram.data_points {
            let tags = origin.tags(&point.attributes);
            let at = point.time_unix_nano;
            if point.count > 0
                && let Some(sum) = point.sum.filter(|sum| sum.is_finite())
            {
                self.point(&average, sum / point.count as f64, &tags, at)?;
            }
            self.point(&count, point.count as f64, &tags, at)?;
            self.distribution(name, &tags, at, cumulative, Histogram::explicit(&point));
        }
        Ok(())
    }

    fn exponential(&mut self, origin: &Origin, name: &str, histogram: ExponentialHistogram) {
        let cumulative = is_cumulative(histogram.aggregation_temporality);
        for point in histogram.data_points {
            let tags = origin.tags(&point.attributes);
            let at = point.time_unix_nano;
            self.distribution(name, &tags, at, cumulative, Histogram::exponential(&point));
        }
    }

    fn distribution(
        &mut self,
        name: &str,
        tags: &Tags,
        time: u64,
        cumulative: bool,
        histogram: Histogram,
    ) {
        let sample = Sample {
            project: self.project,
            name,
            tags,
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
    use opentelemetry_proto::tonic::metrics::v1::{Gauge, ScopeMetrics, Sum};

    use super::*;

    #[test]
    fn only_cumulative_distributions_depend_on_the_upload_before() {
        let depends = |data: Vec<Data>| {
            let metric = |data| Metric {
                data: Some(data),
                ..Metric::default()
            };
            has_cumulative_distributions(&ExportMetricsServiceRequest {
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
