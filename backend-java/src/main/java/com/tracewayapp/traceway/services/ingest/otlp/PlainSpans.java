package com.tracewayapp.traceway.services.ingest.otlp;

import com.google.protobuf.InvalidProtocolBufferException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanContext;
import com.tracewayapp.traceway.repositories.telemetry.SpanRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.services.ingest.CaptureProgress;
import com.tracewayapp.traceway.services.ingest.Healthchecks;
import com.tracewayapp.traceway.util.Slice;
import com.tracewayapp.traceway.util.TextPairs;
import com.tracewayapp.traceway.util.Uuid5;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Span.SpanKind;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.FIXED32;
import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.FIXED64;
import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.LENGTH;
import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.VARINT;

/**
 * Turns the spans of a server program, and the requests and tasks among them, into the same rows as {@link TraceConverter}
 * without the objects in between. An export with anything that means more than that, such as an exception or an AI call, or that
 * is not plain protobuf, is left to it.
 */
final class PlainSpans {
    /** What the first text of a key is looked up for. */
    private static final int ROUTE = 1;
    private static final int METHOD = 2;
    private static final int OLD_METHOD = 3;
    private static final int PATH = 4;
    private static final int CLIENT_ADDRESS = 5;
    private static final int PEER_IP = 6;
    private static final int CONSOLE_COMMAND = 7;
    /** What the first integer of a key is looked up for. */
    private static final int STATUS = 8;
    private static final int OLD_STATUS = 9;
    private static final int BODY_SIZE = 10;
    private static final int OLD_BODY_SIZE = 11;
    private static final int KNOWN = 12;
    private static final int HTTP = 1 << ROUTE | 1 << METHOD | 1 << OLD_METHOD | 1 << PATH;

    private static final WireKeys KEYS = WireAttributes.keys(ExceptionAttributes.STACK_TRACE, ExceptionAttributes.TYPE,
                    ExceptionAttributes.MESSAGE, CaptureProgress.IDS_ATTRIBUTE, TraceConverter.COLLECTION_SOURCE,
                    SpanClassifier.OPENINFERENCE_KIND, HttpSpan.IS_STREAM, HttpSpan.CONTENT_TYPE)
            .with(ROUTE, "http.route").with(METHOD, "http.request.method").with(OLD_METHOD, "http.method").with(PATH, "url.path")
            .with(CLIENT_ADDRESS, "client.address").with(PEER_IP, "net.peer.ip")
            .with(CONSOLE_COMMAND, SpanClassifier.CONSOLE_COMMAND)
            .with(STATUS, "http.response.status_code").with(OLD_STATUS, "http.status_code")
            .with(BODY_SIZE, "http.response.body.size").with(OLD_BODY_SIZE, "http.response_content_length");
    private static final byte[] GEN_AI = SpanClassifier.GEN_AI.getBytes(StandardCharsets.US_ASCII);
    private static final byte[] NOTHING = {};
    private static final byte[] UNMATCHED = "UNMATCHED".getBytes(StandardCharsets.US_ASCII);

    private final Project project;
    private final WireReader in;
    private final WireAttributes attributes;
    private final SpanRows spans;
    private final EndpointRows endpoints;
    private final List<Task> tasks = new ArrayList<>();
    private final SpanIds ids = new SpanIds();
    private final Uuid5 rowIds;
    private final Map<String, Boolean> healthchecks = new HashMap<>();
    private int dropped;
    private Source source;

    private final SpanRows.Row row = new SpanRows.Row();
    private final EndpointRows.Row request = new EndpointRows.Row();
    /** The first text or integer of each key above, and which of the keys the span has at all. */
    private final Slice[] texts = new Slice[STATUS];
    private final long[] integers = new long[KNOWN];
    private int found;
    private int present;
    private byte[] name = new byte[256];

    /** @param healthchecks how many healthy healthchecks were left out */
    record Result(List<Task> tasks, int healthchecks) {}

    private PlainSpans(Project project, byte[] export, SpanRows spans, EndpointRows endpoints) {
        this.project = project;
        this.in = new WireReader(export);
        this.attributes = new WireAttributes(in, KEYS);
        this.spans = spans;
        this.endpoints = endpoints;
        this.rowIds = new Uuid5(project.id());
        Arrays.setAll(texts, _ -> new Slice());
    }

    /** Null when the export is one for {@link TraceConverter}; the rows are then of no use. */
    static @Nullable Result read(Project project, byte[] export, SpanRows spans, EndpointRows endpoints) {
        try {
            PlainSpans plain = new PlainSpans(project, export, spans, endpoints);
            plain.read();
            // Under a healthcheck there may be spans to leave out, and a request inside of another one is none.
            return plain.ids.haveWatched() || !spans.fits() ? null : new Result(plain.tasks, plain.dropped);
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
            readResourceSpans();
            in.leave(outer);
        }
    }

    private void readResourceSpans() throws InvalidProtocolBufferException {
        int start = in.position();
        byte[] envelope = envelope();
        // Also refuses a resource that is not valid when there is nothing in it.
        Resource resource = SpanContexts.of(envelope, NOTHING).resource();
        source = TraceConverter.sourceOf(project, resource.getAttributesList());
        if (TraceConverter.isBrowserSdk(source)) {
            throw WireReader.unusual();
        }
        endpoints.in(source.appVersion(), source.serviceName());
        in.goTo(start);
        while (in.hasMore()) {
            if (in.tag() == (2 << 3 | LENGTH)) {
                int outer = in.enter();
                readScopeSpans(envelope);
                in.leave(outer);
            } else {
                in.skip(in.length());
            }
        }
    }

    private void readScopeSpans(byte[] resource) throws InvalidProtocolBufferException {
        int start = in.position();
        SpanContext context = SpanContexts.of(resource, envelope());
        spans.in(context, source.serviceName());
        in.goTo(start);
        while (in.hasMore()) {
            if (in.tag() == (2 << 3 | LENGTH)) {
                int outer = in.enter();
                readSpan();
                in.leave(outer);
                add();
            } else {
                in.skip(in.length());
            }
        }
    }

    /** What a list has beside its second field, which are its items: a resource or a scope, and the address of a schema. */
    private byte[] envelope() {
        byte[] envelope = NOTHING;
        int last = 0;
        while (in.hasMore()) {
            int start = in.position();
            int tag = in.tag();
            in.skip(in.length());
            if (tag == (2 << 3 | LENGTH)) {
                continue;
            }
            // The library writes each once and in this order.
            if (tag <= last || tag != (1 << 3 | LENGTH) && tag != (3 << 3 | LENGTH)) {
                throw WireReader.unusual();
            }
            last = tag;
            int size = envelope.length;
            envelope = Arrays.copyOf(envelope, size + in.position() - start);
            System.arraycopy(in.bytes(), start, envelope, size, in.position() - start);
        }
        return envelope;
    }

    private void clear() {
        row.traceId.clear();
        row.spanId.clear();
        row.parentSpanId.clear();
        row.name.clear();
        row.kind = 0;
        row.statusCode = 0;
        row.statusMessage.clear();
        row.start = 0;
        row.end = 0;
        row.traceState.clear();
        row.flags = 0;
        row.droppedAttributes = 0;
        row.droppedEvents = 0;
        row.droppedLinks = 0;
        row.attributes.clear();
        found = 0;
        present = 0;
    }

    private void readSpan() throws InvalidProtocolBufferException {
        clear();
        int start = in.position();
        // Whether the library writes the span with the same bytes: fields in their order, each once, none without a value.
        boolean isCanonical = true;
        boolean hasStatus = false;
        int last = 0;
        while (in.hasMore()) {
            int tag = in.tag();
            isCanonical &= tag > last || tag == last && tag == (9 << 3 | LENGTH);
            last = tag;
            boolean hasValue = switch (tag) {
                case 1 << 3 | LENGTH -> readId(row.traceId, 16);
                case 2 << 3 | LENGTH -> readId(row.spanId, 8);
                case 3 << 3 | LENGTH -> readText(row.traceState);
                case 4 << 3 | LENGTH -> readParent();
                case 5 << 3 | LENGTH -> readText(row.name);
                case 6 << 3 | VARINT -> (row.kind = in.count()) != 0;
                case 7 << 3 | FIXED64 -> (row.start = in.fixed64()) != 0;
                case 8 << 3 | FIXED64 -> (row.end = in.fixed64()) != 0;
                case 9 << 3 | LENGTH -> readAttribute();
                case 10 << 3 | VARINT -> (row.droppedAttributes = in.count()) != 0;
                case 12 << 3 | VARINT -> (row.droppedEvents = in.count()) != 0;
                case 14 << 3 | VARINT -> (row.droppedLinks = in.count()) != 0;
                case 15 << 3 | LENGTH -> {
                    if (hasStatus) {
                        throw WireReader.unusual();
                    }
                    hasStatus = true;
                    yield readStatus();
                }
                case 16 << 3 | FIXED32 -> (row.flags = in.fixed32()) != 0;
                default -> throw WireReader.unusual();
            };
            isCanonical &= hasValue;
        }
        isCanonical &= attributes.wereCanonical();
        if (row.traceId.length() == 0 || row.spanId.length() == 0 || !SpanTimes.isStorable(row.start)) {
            throw WireReader.unusual();
        }
        int length = in.position() - start;
        if (isCanonical) {
            row.payload.set(in.bytes(), start, length);
        } else {
            byte[] payload = Span.parser().parseFrom(in.bytes(), start, length).toByteArray();
            row.payload.set(payload, 0, payload.length);
        }
    }

    private boolean readId(Slice target, int size) {
        in.id(target, size);
        return true;
    }

    private boolean readParent() {
        in.bytes(row.parentSpanId);
        int length = row.parentSpanId.length();
        if (length != 0 && length != Long.BYTES) {
            throw WireReader.unusual();
        }
        return length > 0;
    }

    private boolean readText(Slice target) {
        in.text(target);
        return target.length() > 0;
    }

    private boolean readStatus() {
        int outer = in.enter();
        boolean isCanonical = true;
        int last = 0;
        while (in.hasMore()) {
            int tag = in.tag();
            isCanonical &= tag > last;
            last = tag;
            isCanonical &= switch (tag) {
                case 2 << 3 | LENGTH -> readText(row.statusMessage);
                case 3 << 3 | VARINT -> (row.statusCode = in.count()) != 0;
                default -> throw WireReader.unusual();
            };
        }
        in.leave(outer);
        return isCanonical;
    }

    private boolean readAttribute() {
        int key = attributes.readInto(row.attributes);
        if (attributes.type() == WireAttributes.DECIMAL) {
            // A span has it as JSON, its request as text, and those are not always the same.
            throw WireReader.unusual();
        }
        if (key == WireKeys.OTHER) {
            Slice text = attributes.key();
            if (text.length() >= GEN_AI.length && Arrays.equals(GEN_AI, 0, GEN_AI.length,
                    text.bytes(), text.offset(), text.offset() + GEN_AI.length)) {
                throw WireReader.unusual();
            }
        } else if (key > 0) {
            present |= 1 << key;
            boolean isWanted = attributes.type() == (key < STATUS ? WireAttributes.TEXT : WireAttributes.INTEGER);
            if (isWanted && !has(key)) {
                found |= 1 << key;
                if (key < STATUS) {
                    texts[key].set(attributes.text());
                } else {
                    integers[key] = attributes.number();
                }
            }
        }
        return true;
    }

    private boolean has(int key) {
        return (found & 1 << key) != 0;
    }

    /** The first text of the key, empty without one. */
    private Slice text(int key) {
        if (!has(key)) {
            texts[key].clear();
        }
        return texts[key];
    }

    private long integer(int key, int olderKey) {
        return has(key) ? integers[key] : has(olderKey) ? integers[olderKey] : 0;
    }

    /** Adds the span, and the request or task that it is by the rules of {@link SpanClassifier}. */
    private void add() {
        boolean isRoot = row.parentSpanId.length() == 0;
        boolean isInternalRoot = isRoot && row.kind == SpanKind.SPAN_KIND_INTERNAL_VALUE;
        boolean isHttp = (present & HTTP) != 0;
        if (isHttp && (isInternalRoot || row.kind == SpanKind.SPAN_KIND_SERVER_VALUE)) {
            if (!isRoot && !SpanClassifier.hasRemoteParent(row.flags)) {
                ids.watch(row.traceId, row.parentSpanId);
            }
            readRequest();
            if (isHealthcheck()) {
                ids.watch(row.traceId);
                dropped++;
                return;
            }
            request.id = rowId();
            endpoints.add(request, row);
        } else if (row.kind == SpanKind.SPAN_KIND_CONSUMER_VALUE || isInternalRoot && text(CONSOLE_COMMAND).length() > 0) {
            tasks.add(new Task(rowId(), project.id(), row.name.toString(), row.duration(), SpanTimes.toInstant(row.start), "",
                    map(row.attributes), source.appVersion(), source.serviceName(), hex(row.traceId), hex(row.spanId),
                    hex(row.parentSpanId), isRoot));
        }
        ids.add(row.traceId, row.spanId);
        spans.add(row);
    }

    private UUID rowId() {
        byte[] both = Arrays.copyOfRange(row.traceId.bytes(), row.traceId.offset(), row.traceId.offset() + 24);
        System.arraycopy(row.spanId.bytes(), row.spanId.offset(), both, 16, Long.BYTES);
        return rowIds.of(both);
    }

    private static String hex(Slice id) {
        return HexFormat.of().formatHex(id.bytes(), id.offset(), id.offset() + id.length());
    }

    private static Map<String, String> map(TextPairs pairs) {
        Map<String, String> map = HashMap.newHashMap(pairs.count());
        for (int i = 0; i < pairs.count(); i++) {
            map.put(new String(pairs.keyText(i), pairs.keyOffset(i), pairs.keyLength(i), StandardCharsets.UTF_8),
                    new String(pairs.valueText(i), pairs.valueOffset(i), pairs.valueLength(i), StandardCharsets.UTF_8));
        }
        return map;
    }

    /** As {@link HttpSpan#read}. */
    private void readRequest() {
        request.statusCode = (short) integer(STATUS, OLD_STATUS);
        request.bodySize = (int) integer(BODY_SIZE, OLD_BODY_SIZE);
        request.clientIp.set(text(CLIENT_ADDRESS).length() > 0 ? text(CLIENT_ADDRESS) : text(PEER_IP));
        request.isStream = request.statusCode == 101;
        Slice route = text(ROUTE);
        boolean isRoute = route.length() > 0 && route.bytes()[route.offset()] == '/';
        if (request.statusCode == 404 && (!isRoute || isCatchAll(route))) {
            request.endpoint.set(UNMATCHED, 0, UNMATCHED.length);
            return;
        }
        Slice method = text(METHOD).length() > 0 ? text(METHOD) : text(OLD_METHOD);
        if (method.length() == 0) {
            request.endpoint.set(row.name);
            return;
        }
        Slice path = isRoute ? route : text(PATH);
        setEndpoint(method, path.length() == 0 ? row.name : path);
    }

    private void setEndpoint(Slice method, Slice path) {
        int length = method.length() + 1 + path.length();
        if (length > name.length) {
            name = new byte[2 * length];
        }
        System.arraycopy(method.bytes(), method.offset(), name, 0, method.length());
        name[method.length()] = ' ';
        System.arraycopy(path.bytes(), path.offset(), name, method.length() + 1, path.length());
        request.endpoint.set(name, 0, length);
    }

    private static boolean isCatchAll(Slice route) {
        for (int i = route.offset(); i < route.offset() + route.length(); i++) {
            if (route.bytes()[i] != '/' && route.bytes()[i] != '*') {
                return false;
            }
        }
        return true;
    }

    private boolean isHealthcheck() {
        return project.dropHealthyHealthchecks() && request.statusCode < 400 && healthchecks.computeIfAbsent(
                request.endpoint.toString(), endpoint -> Healthchecks.isHealthy(project, endpoint, 0));
    }
}
