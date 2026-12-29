package com.tracewayapp.traceway.services.ingest.otlp;

import com.google.protobuf.InvalidProtocolBufferException;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.services.metrics.MetricRegistration;
import com.tracewayapp.traceway.util.Slice;
import com.tracewayapp.traceway.util.TextPairs;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.metrics.v1.Exemplar;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.resource.v1.Resource;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.FIXED64;
import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.LENGTH;
import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.VARINT;

/**
 * Turns the metrics of a server program into the same points as {@link MetricConverter} without the objects in between. The
 * converter still reads the metrics that are not numbers, and an export that is not plain protobuf.
 */
final class PlainMetrics {
    private static final int GAUGE = 5;
    private static final int SUM = 7;

    private final WireReader in;
    /** No key means more than its text here. */
    private final WireAttributes attributes;
    private final MetricConverter converter;
    private final MetricPointRows rows;
    private final MetricPointRows.Row row = new MetricPointRows.Row();
    private byte[][] resourceTags;
    private byte[] serviceName;

    private PlainMetrics(UUID projectId, byte[] export, MetricPointRows rows) {
        this.in = new WireReader(export);
        this.attributes = new WireAttributes(in, new WireKeys());
        this.converter = new MetricConverter(projectId);
        this.rows = rows;
    }

    /** What the export has beside the rows; null when it is one for {@link MetricConverter}, and the rows are of no use then. */
    static @Nullable ConvertedMetrics read(UUID projectId, byte[] export, MetricPointRows rows) {
        try {
            PlainMetrics plain = new PlainMetrics(projectId, export, rows);
            plain.read();
            return plain.converter.converted();
        } catch (WireReader.UnusualException | InvalidProtocolBufferException e) {
            return null;
        }
    }

    private void read() throws InvalidProtocolBufferException {
        while (in.hasMore()) {
            if (in.tag() != (1 << 3 | LENGTH)) {
                throw WireReader.unusual();
            }
            int outer = in.enter();
            readResourceMetrics();
            in.leave(outer);
        }
    }

    private void readResourceMetrics() throws InvalidProtocolBufferException {
        int start = in.position();
        Slice resource = first();
        converter.in(Resource.parser().parseFrom(resource.bytes(), resource.offset(), resource.length()).getAttributesList());
        resourceTags = texts(converter.resourceTags());
        serviceName = converter.serviceName().getBytes(StandardCharsets.UTF_8);
        in.goTo(start);
        while (in.hasMore()) {
            if (in.tag() == (2 << 3 | LENGTH)) {
                int outer = in.enter();
                readScopeMetrics();
                in.leave(outer);
            } else {
                in.skip(in.length());
            }
        }
    }

    private static byte[][] texts(Map<String, String> tags) {
        byte[][] texts = new byte[2 * tags.size()][];
        int count = 0;
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            texts[count++] = tag.getKey().getBytes(StandardCharsets.UTF_8);
            texts[count++] = tag.getValue().getBytes(StandardCharsets.UTF_8);
        }
        return texts;
    }

    private void readScopeMetrics() throws InvalidProtocolBufferException {
        int start = in.position();
        Slice scope = first();
        InstrumentationScope.parser().parseFrom(scope.bytes(), scope.offset(), scope.length());
        in.goTo(start);
        while (in.hasMore()) {
            if (in.tag() == (2 << 3 | LENGTH)) {
                Slice metric = new Slice();
                in.bytes(metric);
                int next = in.position();
                if (!readNumbers(metric)) {
                    converter.add(Metric.parser().parseFrom(metric.bytes(), metric.offset(), metric.length()));
                    converter.takePoints().forEach(this::add);
                }
                in.goTo(next);
            } else {
                in.skip(in.length());
            }
        }
    }

    /** The first field of a list, a resource or a scope. Its second one are the items, and the third the address of a schema. */
    private Slice first() {
        Slice first = new Slice();
        Slice schemaUrl = new Slice();
        boolean isSeen = false;
        while (in.hasMore()) {
            switch (in.tag()) {
                case 1 << 3 | LENGTH -> {
                    if (isSeen) {
                        throw WireReader.unusual();
                    }
                    isSeen = true;
                    in.bytes(first);
                }
                case 2 << 3 | LENGTH -> in.skip(in.length());
                case 3 << 3 | LENGTH -> in.text(schemaUrl);
                default -> throw WireReader.unusual();
            }
        }
        return first;
    }

    /** False for a metric that is not a gauge or sum of numbers. */
    private boolean readNumbers(Slice metric) throws InvalidProtocolBufferException {
        int outer = in.enter(metric.offset(), metric.length());
        row.name.clear();
        Slice other = new Slice();
        Slice unit = new Slice();
        Slice data = new Slice();
        int type = 0;
        while (in.hasMore()) {
            int tag = in.tag();
            switch (tag) {
                case 1 << 3 | LENGTH -> in.text(row.name);
                case 2 << 3 | LENGTH -> in.text(other);
                case 3 << 3 | LENGTH -> in.text(unit);
                case GAUGE << 3 | LENGTH, SUM << 3 | LENGTH -> {
                    if (type != 0) {
                        throw WireReader.unusual();
                    }
                    type = tag >> 3;
                    in.bytes(data);
                }
                default -> {
                    in.leave(outer);
                    return false;
                }
            }
        }
        if (type != 0) {
            in.enter(data.offset(), data.length());
            boolean isMonotonic = readPoints(type == SUM);
            converter.register(row.name.toString(), unit.toString(),
                    isMonotonic ? MetricRegistration.COUNTER : MetricRegistration.GAUGE);
        }
        in.leave(outer);
        return true;
    }

    /** Whether the numbers only grow. */
    private boolean readPoints(boolean isSum) throws InvalidProtocolBufferException {
        boolean isMonotonic = false;
        while (in.hasMore()) {
            int tag = in.tag();
            if (tag == (1 << 3 | LENGTH)) {
                int outer = in.enter();
                readPoint();
                in.leave(outer);
                rows.add(row);
            } else if (isSum && tag == (2 << 3 | VARINT)) {
                in.varint();
            } else if (isSum && tag == (3 << 3 | VARINT)) {
                isMonotonic = in.varint() != 0;
            } else {
                throw WireReader.unusual();
            }
        }
        return isMonotonic;
    }

    /** Its own attributes win over those of the resource, and the name of the service over both. */
    private void readPoint() throws InvalidProtocolBufferException {
        TextPairs tags = row.tags;
        tags.clear();
        for (int i = 0; i < resourceTags.length; i += 2) {
            tags.add(resourceTags[i], resourceTags[i + 1]);
        }
        row.value = 0;
        row.time = 0;
        while (in.hasMore()) {
            switch (in.tag()) {
                case 2 << 3 | FIXED64 -> in.fixed64();
                case 3 << 3 | FIXED64 -> row.time = in.fixed64();
                case 4 << 3 | FIXED64 -> row.value = Double.longBitsToDouble(in.fixed64());
                case 5 << 3 | LENGTH -> {
                    int length = in.length();
                    // Nobody reads them, but they have to be valid.
                    Exemplar.parser().parseFrom(in.bytes(), in.position(), length);
                    in.skip(length);
                }
                case 6 << 3 | FIXED64 -> row.value = in.fixed64();
                case 7 << 3 | LENGTH -> attributes.readInto(tags);
                case 8 << 3 | VARINT -> in.varint();
                default -> throw WireReader.unusual();
            }
        }
        if (serviceName.length > 0) {
            tags.add(MetricConverter.SERVER_NAME, serviceName);
        }
    }

    private void add(MetricPoint point) {
        row.name.set(point.name());
        row.value = point.value();
        row.time = SpanTimes.toNanos(point.recordedAt());
        row.tags.clear();
        byte[][] tags = texts(point.tags());
        for (int i = 0; i < tags.length; i += 2) {
            row.tags.add(tags[i], tags[i + 1]);
        }
        rows.add(row);
    }
}
