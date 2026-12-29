package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.metrics.v1.Exemplar;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogram;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Gauge;
import io.opentelemetry.proto.metrics.v1.Histogram;
import io.opentelemetry.proto.metrics.v1.HistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import io.opentelemetry.proto.metrics.v1.ScopeMetrics;
import io.opentelemetry.proto.metrics.v1.Sum;
import io.opentelemetry.proto.metrics.v1.Summary;
import io.opentelemetry.proto.resource.v1.Resource;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.TEXTS;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.attribute;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.attributes;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.list;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.map;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.pick;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Whatever is read in place becomes the same points as through {@link MetricConverter}. */
class PlainMetricsTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final long NOW = 1_790_000_000_000_000_000L;

    private static final class Points implements MetricPointRows {
        private final List<MetricPoint> points = new ArrayList<>();

        @Override
        public void add(Row row) {
            points.add(new MetricPoint(PROJECT, row.name.toString(), row.value, map(row.tags), SpanTimes.toInstant(row.time)));
        }

        @Override
        public int count() {
            return points.size();
        }

        @Override
        public void insert() {}

        @Override
        public void close() {}
    }

    /** Null when the export is left to the converter. */
    private static List<Object> readInPlace(byte[] export) {
        Points points = new Points();
        ConvertedMetrics others = PlainMetrics.read(PROJECT, export, points);
        return others == null ? null : values(points.points, others);
    }

    private static List<Object> convert(byte[] export) throws Exception {
        ConvertedMetrics converted = MetricConverter.convert(PROJECT, ExportMetricsServiceRequest.parseFrom(export));
        return values(converted.points(), converted);
    }

    private static List<Object> values(List<MetricPoint> points, ConvertedMetrics converted) {
        return List.of(points, converted.registrations(), converted.histograms().stream().map(sample -> List.of(sample.name(),
                sample.at().getEpochSecond() > NOW / 1_000_000_000 ? "now" : sample.at(), sample.tags(), sample.cumulative(),
                sample.histogram().count(), sample.histogram().sum())).toList());
    }

    private static NumberDataPoint number(Random random) {
        NumberDataPoint.Builder point = NumberDataPoint.newBuilder().addAllAttributes(attributes(random))
                .setTimeUnixNano(random.nextInt(4) == 0 ? random.nextLong() : NOW + random.nextInt())
                .setStartTimeUnixNano(random.nextInt(2)).setFlags(random.nextInt(2));
        if (random.nextInt(5) == 0) {
            point.addAttributes(attribute(pick(random, "server_name", "host.name"), text(pick(random, TEXTS))));
        }
        switch (random.nextInt(4)) {
            case 0 -> point.setAsInt(random.nextLong());
            case 1 -> point.setAsDouble(random.nextInt(4) == 0 ? Double.NaN : random.nextGaussian());
            case 2 -> point.setAsDouble(0);
            default -> { }
        }
        return random.nextInt(8) > 0 ? point.build() : point.addExemplars(Exemplar.newBuilder().setAsInt(random.nextInt()))
                .build();
    }

    private static List<NumberDataPoint> numbers(Random random) {
        List<NumberDataPoint> points = new ArrayList<>();
        for (int i = random.nextInt(4); i > 0; i--) {
            points.add(number(random));
        }
        return points;
    }

    private static AggregationTemporality temporality(Random random) {
        return AggregationTemporality.forNumber(random.nextInt(3));
    }

    private static Metric metric(Random random) {
        Metric.Builder metric = Metric.newBuilder().setName(pick(random, TEXTS)).setUnit(pick(random, TEXTS))
                .setDescription(pick(random, TEXTS));
        switch (random.nextInt(10)) {
            case 0 -> { }
            case 1 -> metric.setSummary(Summary.newBuilder());
            case 2 -> metric.setHistogram(Histogram.newBuilder().setAggregationTemporality(temporality(random))
                    .addDataPoints(HistogramDataPoint.newBuilder().setTimeUnixNano(NOW).setCount(3).setSum(random.nextInt(9))
                            .addBucketCounts(1).addBucketCounts(2).addExplicitBounds(5).addAllAttributes(attributes(random))));
            case 3 -> metric.setExponentialHistogram(ExponentialHistogram.newBuilder()
                    .setAggregationTemporality(temporality(random))
                    .addDataPoints(ExponentialHistogramDataPoint.newBuilder().setTimeUnixNano(NOW).setCount(2).setZeroCount(2)));
            case 4, 5, 6 -> metric.setSum(Sum.newBuilder().setIsMonotonic(random.nextBoolean())
                    .setAggregationTemporality(temporality(random)).addAllDataPoints(numbers(random)));
            default -> metric.setGauge(Gauge.newBuilder().addAllDataPoints(numbers(random)));
        }
        return metric.build();
    }

    private static ExportMetricsServiceRequest export(Random random) {
        ExportMetricsServiceRequest.Builder export = ExportMetricsServiceRequest.newBuilder();
        for (int i = random.nextInt(3); i >= 0; i--) {
            ResourceMetrics.Builder resource = ResourceMetrics.newBuilder().setSchemaUrl(pick(random, TEXTS));
            if (random.nextInt(4) > 0) {
                resource.setResource(Resource.newBuilder().addAttributes(attribute("service.name", text(pick(random, TEXTS))))
                        .addAttributes(attribute("host.name", text(pick(random, TEXTS)))).addAllAttributes(attributes(random)));
            }
            for (int j = random.nextInt(3); j > 0; j--) {
                ScopeMetrics.Builder scope = ScopeMetrics.newBuilder().setSchemaUrl(pick(random, TEXTS));
                if (random.nextInt(4) > 0) {
                    scope.setScope(InstrumentationScope.newBuilder().setName(pick(random, TEXTS))
                            .addAllAttributes(attributes(random)));
                }
                for (int k = random.nextInt(5); k > 0; k--) {
                    scope.addMetrics(metric(random));
                }
                resource.addScopeMetrics(scope);
            }
            export.addResourceMetrics(resource);
        }
        return export.build();
    }

    @Test
    void readsTheSamePoints() throws Exception {
        Random random = new Random(1);
        for (int i = 0; i < 10_000; i++) {
            byte[] export = export(random).toByteArray();
            assertEquals(convert(export), readInPlace(export), "export " + i);
        }
    }

    /** The converter refuses the ones that are broken, and reads the rest as the protobuf library does. */
    @Test
    void readsNothingElseFromBrokenOrStrangeExports() throws Exception {
        Random random = new Random(2);
        int read = 0;
        for (int i = 0; i < 100_000; i++) {
            byte[] export = export(random).toByteArray();
            for (int changes = 1 + random.nextInt(3); changes > 0; changes--) {
                export[random.nextInt(export.length)] = (byte) random.nextInt(256);
            }
            List<Object> inPlace = readInPlace(export);
            if (inPlace != null) {
                assertEquals(convert(export), inPlace, "export " + i);
                read++;
            }
        }
        assertTrue(read > 1000, read + " were read in place");
    }

    private static byte[] single(NumberDataPoint.Builder point) {
        return ExportMetricsServiceRequest.newBuilder().addResourceMetrics(ResourceMetrics.newBuilder().addScopeMetrics(
                ScopeMetrics.newBuilder().addMetrics(Metric.newBuilder().setName("queue").setGauge(Gauge.newBuilder()
                        .addDataPoints(point))))).build().toByteArray();
    }

    @Test
    void leavesTagsThatAreNotText() {
        assertNotNull(readInPlace(single(NumberDataPoint.newBuilder())));
        assertNull(readInPlace(single(NumberDataPoint.newBuilder().addAttributes(attribute("a", list("b"))))));
    }
}
