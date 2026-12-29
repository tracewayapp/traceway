package com.tracewayapp.traceway.services.ingest.otlp;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.repositories.telemetry.LogRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.common.v1.KeyValueList;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.resource.v1.Resource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.TEXTS;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.attribute;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.attributes;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.hex;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.id;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.list;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.map;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.pick;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.scalar;
import static com.tracewayapp.traceway.services.ingest.otlp.RandomOtlp.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Whatever is read in place becomes the same rows as through {@link LogConverter}. */
class PlainLogsTest {
    private static final Project PROJECT = new Project(UUID.randomUUID(), "Shop", "token", "opentelemetry", 1, Instant.EPOCH,
            null, false, List.of(), List.of(), List.of(), List.of("en"));
    private static final UUID NO_ID = new UUID(0, 0);

    /** Keeps the rows as records. */
    private static final class Records implements LogRows {
        private final List<LogRecord> records = new ArrayList<>();
        private Scope scope;

        @Override
        public void in(Scope next) {
            scope = next;
        }

        @Override
        public void add(Row row) {
            records.add(new LogRecord(NO_ID, PROJECT.id(), SpanTimes.toInstant(row.time), hex(row.traceId), hex(row.spanId),
                    row.traceFlags, row.severityText.toString(), row.severityNumber, scope.serviceName(), row.body.toString(),
                    scope.resourceSchemaUrl(), scope.resourceAttributes(), scope.scopeSchemaUrl(), scope.scopeName(),
                    scope.scopeVersion(), scope.scopeAttributes(), map(row.attributes)));
        }

        @Override
        public int count() {
            return records.size();
        }

        @Override
        public void insert() {}

        @Override
        public void close() {}
    }

    /** Null when the export is left to the converter. */
    private static List<LogRecord> readInPlace(byte[] export) {
        Records rows = new Records();
        return PlainLogs.read(PROJECT, export, rows) ? rows.records : null;
    }

    private static List<LogRecord> convert(byte[] export) throws InvalidProtocolBufferException {
        return LogConverter.convert(null, PROJECT, "", ExportLogsServiceRequest.parseFrom(export)).records().stream()
                .map(r -> new LogRecord(NO_ID, r.projectId(), r.timestamp(), r.traceId(), r.spanId(), r.traceFlags(),
                        r.severityText(), r.severityNumber(), r.serviceName(), r.body(), r.resourceSchemaUrl(),
                        r.resourceAttributes(), r.scopeSchemaUrl(), r.scopeName(), r.scopeVersion(), r.scopeAttributes(),
                        r.logAttributes())).toList();
    }

    private static AnyValue body(Random random) {
        return switch (random.nextInt(8)) {
            case 0 -> list("a", "<b>");
            case 1 -> AnyValue.newBuilder().setKvlistValue(KeyValueList.newBuilder().addValues(attribute("b", scalar(random)))
                    .addValues(attribute("a", list("c")))).build();
            case 2 -> AnyValue.newBuilder().setBytesValue(ByteString.copyFrom(new byte[] {1, 2, (byte) 0xff})).build();
            default -> scalar(random);
        };
    }

    private static io.opentelemetry.proto.logs.v1.LogRecord.Builder record(Random random) {
        var record = io.opentelemetry.proto.logs.v1.LogRecord.newBuilder()
                .setTimeUnixNano(random.nextInt(4) == 0 ? 0 : random.nextLong())
                .setObservedTimeUnixNano(random.nextInt(4) == 0 ? 0 : 1_700_000_000_000_000_000L)
                .setSeverityNumberValue(random.nextInt(4) == 0 ? random.nextInt() : random.nextInt(25))
                .setSeverityText(pick(random, TEXTS)).setFlags(random.nextInt(3) * 257)
                        .setDroppedAttributesCount(random.nextInt(2))
                .setTraceId(id(random, 16)).setSpanId(id(random, 8)).addAllAttributes(attributes(random));
        if (random.nextInt(5) > 0) {
            record.setBody(body(random));
        }
        return record;
    }

    private static ExportLogsServiceRequest export(Random random) {
        ExportLogsServiceRequest.Builder export = ExportLogsServiceRequest.newBuilder();
        for (int i = random.nextInt(3); i >= 0; i--) {
            ResourceLogs.Builder resource = ResourceLogs.newBuilder().setSchemaUrl(pick(random, TEXTS));
            if (random.nextInt(4) > 0) {
                resource.setResource(Resource.newBuilder().addAttributes(attribute("service.name", text(pick(random, TEXTS))))
                        .addAllAttributes(attributes(random)));
            }
            for (int j = random.nextInt(3); j > 0; j--) {
                ScopeLogs.Builder scope = ScopeLogs.newBuilder().setSchemaUrl(pick(random, TEXTS));
                if (random.nextInt(4) > 0) {
                    scope.setScope(InstrumentationScope.newBuilder().setName(pick(random, TEXTS)).setVersion(pick(random, TEXTS))
                            .addAllAttributes(attributes(random)));
                }
                for (int k = random.nextInt(4); k > 0; k--) {
                    scope.addLogRecords(record(random));
                }
                resource.addScopeLogs(scope);
            }
            export.addResourceLogs(resource);
        }
        return export.build();
    }

    @Test
    void readsTheSameRows() throws Exception {
        Random random = new Random(1);
        for (int i = 0; i < 3000; i++) {
            byte[] export = export(random).toByteArray();
            assertEquals(convert(export), readInPlace(export), "export " + i);
        }
    }

    /** The converter refuses the ones that are broken, and reads the rest as the protobuf library does. */
    @Test
    void readsNothingElseFromBrokenOrStrangeExports() throws Exception {
        Random random = new Random(2);
        int read = 0;
        for (int i = 0; i < 60_000; i++) {
            byte[] export = export(random).toByteArray();
            for (int changes = 1 + random.nextInt(3); changes > 0; changes--) {
                export[random.nextInt(export.length)] = (byte) random.nextInt(256);
            }
            List<LogRecord> inPlace = readInPlace(export);
            if (inPlace != null) {
                assertEquals(convert(export), inPlace, "export " + i);
                read++;
            }
        }
        assertTrue(read > 1000, read + " were read in place");
    }

    private static byte[] single(Consumer<io.opentelemetry.proto.logs.v1.LogRecord.Builder> change, KeyValue... resource) {
        var record = io.opentelemetry.proto.logs.v1.LogRecord.newBuilder().setBody(text("hello"));
        change.accept(record);
        return ExportLogsServiceRequest.newBuilder().addResourceLogs(ResourceLogs.newBuilder()
                .setResource(Resource.newBuilder().addAllAttributes(List.of(resource)))
                .addScopeLogs(ScopeLogs.newBuilder().addLogRecords(record))).build().toByteArray();
    }

    @Test
    void leavesWhatIsMoreThanARow() {
        assertTrue(readInPlace(single(_ -> {})) != null);
        for (byte[] export : List.of(
                single(record -> record.setEventName("exception")),
                single(record -> record.addAttributes(attribute("event.name", text("session.start")))),
                single(record -> record.addAttributes(attribute("traceway.capture.ids", text("a")))),
                single(record -> record.addAttributes(attribute("tags", list("a")))))) {
            assertFalse(PlainLogs.read(PROJECT, export, new Records()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"nodejs", "swift", "android"})
    void leavesTracesThatAreRewritten(String language) {
        KeyValue sdk = attribute("telemetry.sdk.language", text(language));
        assertTrue(readInPlace(single(_ -> {}, sdk)) != null);
        assertEquals(null, readInPlace(single(record -> record.addAttributes(attribute("exception.stacktrace", text("at x"))),
                sdk)));
    }
}
