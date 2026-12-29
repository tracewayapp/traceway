package com.tracewayapp.traceway.services.ingest.otlp;

import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.FIXED32;
import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.FIXED64;
import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.LENGTH;
import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.VARINT;

import com.google.protobuf.InvalidProtocolBufferException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.telemetry.LogRows;
import com.tracewayapp.traceway.services.ingest.CaptureProgress;
import com.tracewayapp.traceway.util.Slice;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.resource.v1.Resource;
import java.util.Locale;
import java.util.Map;

/**
 * Turns the logs of a server program, which are rows and nothing else, into the same rows as {@link LogConverter} without the
 * objects in between. An export with anything that means more than that, or that is not plain protobuf, is left to it.
 */
final class PlainLogs {
    private static final Slice[] SEVERITY_NAMES = names();
    /** An event may be an issue or a session, a capture wants to know that data arrived. */
    private static final WireKeys KEYS = WireAttributes.keys(Events.NAME, CaptureProgress.IDS_ATTRIBUTE);

    private final Project project;
    private final WireReader in;
    private final WireAttributes attributes;
    private final LogRows rows;
    private final LogRows.Row row = new LogRows.Row();

    private PlainLogs(Project project, byte[] export, LogRows rows) {
        this.project = project;
        this.in = new WireReader(export);
        this.attributes = new WireAttributes(in, KEYS);
        this.rows = rows;
    }

    /** False when the export is one for {@link LogConverter}; the rows are then of no use. */
    static boolean read(Project project, byte[] export, LogRows rows) {
        try {
            new PlainLogs(project, export, rows).read();
            return true;
        } catch (WireReader.UnusualException | InvalidProtocolBufferException e) {
            return false;
        }
    }

    private void read() throws InvalidProtocolBufferException {
        while (in.hasMore()) {
            if (in.tag() != (1 << 3 | LENGTH)) {
                throw WireReader.unusual();
            }
            int outer = in.enter();
            readResourceLogs();
            in.leave(outer);
        }
    }

    /** The records come before the address of the schema, and maybe before the resource, so those are looked up first. */
    private void readResourceLogs() throws InvalidProtocolBufferException {
        int start = in.position();
        Slice resource = null;
        Slice schemaUrl = new Slice();
        while (in.hasMore()) {
            switch (in.tag()) {
                case 1 << 3 | LENGTH -> resource = readOnce(resource);
                case 2 << 3 | LENGTH -> in.skip(in.length());
                case 3 << 3 | LENGTH -> in.text(schemaUrl);
                default -> throw WireReader.unusual();
            }
        }
        Resource sent = resource == null ? Resource.getDefaultInstance()
                : Resource.parser().parseFrom(resource.bytes(), resource.offset(), resource.length());
        Source source = Source.of(project, sent.getAttributesList());
        Map<String, String> scalars = LogConverter.normalizedScalars(sent.getAttributesList());
        in.goTo(start);
        while (in.hasMore()) {
            if (in.tag() == (2 << 3 | LENGTH)) {
                int outer = in.enter();
                readScopeLogs(source, schemaUrl.toString(), scalars);
                in.leave(outer);
            } else {
                in.skip(in.length());
            }
        }
    }

    private Slice readOnce(Slice before) {
        if (before != null) {
            throw WireReader.unusual();
        }
        Slice message = new Slice();
        in.bytes(message);
        return message;
    }

    private void readScopeLogs(Source source, String resourceSchemaUrl, Map<String, String> resource)
            throws InvalidProtocolBufferException {
        int start = in.position();
        Slice scope = null;
        Slice schemaUrl = new Slice();
        while (in.hasMore()) {
            switch (in.tag()) {
                case 1 << 3 | LENGTH -> scope = readOnce(scope);
                case 2 << 3 | LENGTH -> in.skip(in.length());
                case 3 << 3 | LENGTH -> in.text(schemaUrl);
                default -> throw WireReader.unusual();
            }
        }
        InstrumentationScope sent = scope == null ? InstrumentationScope.getDefaultInstance()
                : InstrumentationScope.parser().parseFrom(scope.bytes(), scope.offset(), scope.length());
        rows.in(new LogRows.Scope(source.serviceName(), resourceSchemaUrl, resource, schemaUrl.toString(), sent.getName(),
                sent.getVersion(), LogConverter.normalizedScalars(sent.getAttributesList())));
        boolean rewritesTraces = source.rewritesTraces(sent.getName());
        in.goTo(start);
        while (in.hasMore()) {
            if (in.tag() == (2 << 3 | LENGTH)) {
                int outer = in.enter();
                readRecord(rewritesTraces);
                in.leave(outer);
                rows.add(row);
            } else {
                in.skip(in.length());
            }
        }
    }

    private void readRecord(boolean rewritesTraces) throws InvalidProtocolBufferException {
        row.traceId.clear();
        row.spanId.clear();
        row.traceFlags = 0;
        row.severityText.clear();
        row.severityNumber = 0;
        row.body.clear();
        row.attributes.clear();
        long time = 0;
        long observedTime = 0;
        boolean hasBody = false;
        while (in.hasMore()) {
            switch (in.tag()) {
                case 1 << 3 | FIXED64 -> time = in.fixed64();
                case 2 << 3 | VARINT -> row.severityNumber = (int) in.varint() & 0xff;
                case 3 << 3 | LENGTH -> in.text(row.severityText);
                case 5 << 3 | LENGTH -> {
                    if (hasBody) {
                        throw WireReader.unusual();
                    }
                    hasBody = true;
                    readBody();
                }
                case 6 << 3 | LENGTH -> attributes.readInto(row.attributes);
                case 7 << 3 | VARINT -> in.varint();
                case 8 << 3 | FIXED32 -> row.traceFlags = in.fixed32() & 0xff;
                case 9 << 3 | LENGTH -> in.id(row.traceId, 16);
                case 10 << 3 | LENGTH -> in.id(row.spanId, 8);
                case 11 << 3 | FIXED64 -> observedTime = in.fixed64();
                default -> throw WireReader.unusual();
            }
        }
        row.time = time == 0 ? observedTime : time;
        spellSeverity();
        if (rewritesTraces && WireAttributes.haveStackTrace(row.attributes)) {
            throw WireReader.unusual();
        }
    }

    /** A text, or anything that is written as one. */
    private void readBody() throws InvalidProtocolBufferException {
        int length = in.length();
        int start = in.position();
        int outer = in.enter(start, length);
        if (length > 0 && in.tag() == (1 << 3 | LENGTH)) {
            in.text(row.body);
            if (!in.hasMore()) {
                in.leave(outer);
                return;
            }
        }
        row.body.set(Attributes.text(AnyValue.parser().parseFrom(in.bytes(), start, length)));
        in.goTo(start + length);
        in.leave(outer);
    }

    /** The name in capitals, or the one of the number. */
    private void spellSeverity() {
        Slice text = row.severityText;
        if (text.length() == 0) {
            Slice name = SEVERITY_NAMES[row.severityNumber];
            text.set(name.bytes(), name.offset(), name.length());
            return;
        }
        for (int i = text.offset(); i < text.offset() + text.length(); i++) {
            byte each = text.bytes()[i];
            if (each < 0 || each >= 'a' && each <= 'z') {
                text.set(text.toString().toUpperCase(Locale.ROOT));
                return;
            }
        }
    }

    private static Slice[] names() {
        Slice[] names = new Slice[0x100];
        for (int number = 0; number < names.length; number++) {
            names[number] = new Slice();
            names[number].set(LogConverter.severityName(number));
        }
        return names;
    }
}
