package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.services.clientmetrics.Histograms;
import com.tracewayapp.traceway.services.ingest.otlp.ConvertedMetrics.SeriesSample;
import com.tracewayapp.traceway.services.metrics.MetricRegistration;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.metrics.v1.HistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;

/** Turns a metric export of a backend project into stored points and distributions. */
final class MetricConverter {
    /**
     * The resource attributes copied onto every point. Several collector receivers (processes, containers, pods, databases)
     * name what a point is about only on the resource, so without them their points look identical save for the value. A list
     * and not all of them, so another receiver cannot multiply the stored series.
     */
    private static final List<String> RESOURCE_TAGS = List.of(
            "host.name", "host.id", "host.arch", "os.type", "os.description", "cloud.provider", "cloud.region",
            "cloud.availability_zone", "process.pid", "process.executable.name", "process.command_line", "process.owner",
            "container.name", "container.image.name", "k8s.pod.name", "k8s.namespace.name", "k8s.node.name",
            "k8s.deployment.name", "k8s.container.name", "k8s.cluster.name", "postgresql.database.name");

    private static final String SERVER_NAME_TAG = "server_name";
    static final byte[] SERVER_NAME = SERVER_NAME_TAG.getBytes(StandardCharsets.US_ASCII);

    private final UUID projectId;
    private List<MetricPoint> points = new ArrayList<>();
    private final Map<String, MetricRegistration> registrations = new LinkedHashMap<>();
    private final List<SeriesSample> histograms = new ArrayList<>();
    private String serviceName;
    private Map<String, String> resourceTags;

    MetricConverter(UUID projectId) {
        this.projectId = projectId;
    }

    static ConvertedMetrics convert(UUID projectId, ExportMetricsServiceRequest request) {
        MetricConverter converter = new MetricConverter(projectId);
        request.getResourceMetricsList().forEach(converter::add);
        return converter.converted();
    }

    ConvertedMetrics converted() {
        return new ConvertedMetrics(points, List.copyOf(registrations.values()), histograms);
    }

    /** The points since the last call, which are not part of {@link #converted} then. */
    List<MetricPoint> takePoints() {
        List<MetricPoint> taken = points;
        points = new ArrayList<>();
        return taken;
    }

    private void add(ResourceMetrics metrics) {
        in(metrics.getResource().getAttributesList());
        metrics.getScopeMetricsList().forEach(scope -> scope.getMetricsList().forEach(this::add));
    }

    /** The metrics that are added next are of this resource. */
    void in(List<KeyValue> resource) {
        serviceName = Attributes.string(resource, "service.name");
        resourceTags = resourceTags(resource);
    }

    String serviceName() {
        return serviceName;
    }

    Map<String, String> resourceTags() {
        return resourceTags;
    }

    private static Map<String, String> resourceTags(List<KeyValue> resource) {
        Map<String, String> tags = new TreeMap<>();
        Map<String, String> all = Attributes.scalars(resource);
        if (all != null) {
            for (String key : RESOURCE_TAGS) {
                String value = all.getOrDefault(key, "");
                if (!value.isEmpty()) {
                    tags.put(key, value);
                }
            }
        }
        return tags;
    }

    void add(Metric metric) {
        String name = metric.getName();
        switch (metric.getDataCase()) {
            case GAUGE -> {
                metric.getGauge().getDataPointsList().forEach(point -> add(name, point));
                register(name, metric.getUnit(), MetricRegistration.GAUGE);
            }
            case SUM -> {
                metric.getSum().getDataPointsList().forEach(point -> add(name, point));
                register(name, metric.getUnit(),
                        metric.getSum().getIsMonotonic() ? MetricRegistration.COUNTER : MetricRegistration.GAUGE);
            }
            case EXPONENTIAL_HISTOGRAM -> {
                boolean cumulative = isCumulative(metric.getExponentialHistogram().getAggregationTemporality());
                metric.getExponentialHistogram().getDataPointsList().forEach(point -> addHistogram(name, point.getTimeUnixNano(),
                        tags(point.getAttributesList()), Histograms.of(point, 1), cumulative));
                register(name, metric.getUnit(), MetricRegistration.HISTOGRAM);
            }
            case HISTOGRAM -> {
                boolean cumulative = isCumulative(metric.getHistogram().getAggregationTemporality());
                register(name, metric.getUnit(), MetricRegistration.HISTOGRAM);
                metric.getHistogram().getDataPointsList().forEach(point -> add(name, point, cumulative));
                register(name + ".avg", metric.getUnit(), MetricRegistration.GAUGE);
                register(name + ".count", "count", MetricRegistration.COUNTER);
            }
            default -> { }
        }
    }

    private static boolean isCumulative(AggregationTemporality temporality) {
        return temporality != AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA;
    }

    /** The first metric of a name decides its unit and type. */
    void register(String name, String unit, String type) {
        registrations.putIfAbsent(name, new MetricRegistration(name, unit, type));
    }

    private void add(String name, NumberDataPoint point) {
        double value = point.hasAsInt() ? point.getAsInt() : point.getAsDouble();
        points.add(new MetricPoint(projectId, name, value, tags(point.getAttributesList()),
                SpanTimes.toInstant(point.getTimeUnixNano())));
    }

    private void add(String name, HistogramDataPoint point, boolean cumulative) {
        SortedMap<String, String> tags = tags(point.getAttributesList());
        Instant at = SpanTimes.toInstant(point.getTimeUnixNano());
        if (point.getBucketCountsCount() > 0) {
            addHistogram(name, point.getTimeUnixNano(), tags, Histograms.of(point, 1), cumulative);
        }
        double count = unsigned(point.getCount());
        if (count > 0 && point.hasSum()) {
            points.add(new MetricPoint(projectId, name + ".avg", point.getSum() / count, tags, at));
        }
        points.add(new MetricPoint(projectId, name + ".count", count, tags, at));
    }

    private void addHistogram(String name, long time, SortedMap<String, String> tags, Histogram histogram, boolean cumulative) {
        histograms.add(new SeriesSample(name, time == 0 ? Instant.now() : SpanTimes.toInstant(time), tags, histogram,
                cumulative));
    }

    private static double unsigned(long value) {
        return value >= 0 ? value : ((value >>> 1) | (value & 1)) * 2.0;
    }

    private SortedMap<String, String> tags(List<KeyValue> attributes) {
        SortedMap<String, String> tags = new TreeMap<>(resourceTags);
        Map<String, String> own = Attributes.scalars(attributes);
        if (own != null) {
            tags.putAll(own);
        }
        if (!serviceName.isEmpty()) {
            tags.put(SERVER_NAME_TAG, serviceName);
        }
        return tags;
    }
}
