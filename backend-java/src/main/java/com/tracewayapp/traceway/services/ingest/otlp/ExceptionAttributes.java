package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.Uuids;
import io.opentelemetry.proto.common.v1.KeyValue;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

/** What an exception's surroundings say about it: its id, session, debug ids and the attributes its issue shows. */
final class ExceptionAttributes {
    static final String EXCEPTION_ID = "traceway.exception.id";
    static final String STACK_TRACE = "exception.stacktrace";
    static final String TYPE = "exception.type";
    static final String MESSAGE = "exception.message";
    static final String SDK_LANGUAGE = "telemetry.sdk.language";

    private static final int MAX_DEBUG_IDS_BYTES = 64 << 10;
    private static final int MAX_DEBUG_IDS = 500;
    /**
     * Browser and mobile SDKs describe the user, device and session on the resource rather than on each record, so these
     * are what an issue page needs to tell one client's exception from another's.
     */
    private static final List<String> CLIENT_RESOURCE_PREFIXES =
            List.of("browser.", "os.", "device.", "user_agent.", "user.", "enduser.", "session.", "deployment.");

    private ExceptionAttributes() {}

    /** The ECMA-426 debug ids the SDK found in the stack's bundles, by file name; null when there are none to use. */
    @SafeVarargs
    static Map<String, String> debugIds(List<KeyValue>... sets) {
        String raw = Attributes.firstString(AttributeText.DEBUG_IDS, sets);
        if (raw.isEmpty() || Strings.utf8Length(raw) > MAX_DEBUG_IDS_BYTES) {
            return null;
        }
        try {
            Map<String, String> ids = Json.decode(raw.getBytes(StandardCharsets.UTF_8),
                    new TypeReference<Map<String, String>>() {});
            return ids == null || ids.isEmpty() || ids.size() > MAX_DEBUG_IDS ? null : ids;
        } catch (JacksonException e) {
            return null;
        }
    }

    /** Null for a session id that is not a UUID: the session columns are UUID typed. */
    @SafeVarargs
    static UUID sessionId(List<KeyValue>... sets) {
        return uuidOrNull(Attributes.firstString(AttributeText.SESSION_ID, sets));
    }

    /**
     * Honours the id the SDK generated, so a replay clip sent on another request can name the exception and a retried
     * export writes the same id again.
     */
    static UUID exceptionId(List<KeyValue> attributes, Supplier<UUID> fallback) {
        UUID id = uuidOrNull(Attributes.string(attributes, EXCEPTION_ID));
        return id == null ? fallback.get() : id;
    }

    private static UUID uuidOrNull(String text) {
        UUID id = text.isEmpty() ? null : Uuids.parse(text);
        return id == null || Uuids.isNil(id) ? null : id;
    }

    static Map<String, String> clientResource(List<KeyValue> resource) {
        Map<String, String> result = new HashMap<>();
        Map<String, String> all = Attributes.scalars(resource);
        if (all != null) {
            all.forEach((key, value) -> {
                if (key.equals("service.instance.id") || CLIENT_RESOURCE_PREFIXES.stream().anyMatch(key::startsWith)) {
                    result.put(key, value);
                }
            });
        }
        return result;
    }

    /** The record's own attributes over the client's, without the keys that only steer ingest. */
    static Map<String, String> merged(List<KeyValue> resource, Map<String, String> own) {
        Map<String, String> result = clientResource(resource);
        if (own != null) {
            result.putAll(own);
        }
        result.remove(STACK_TRACE);
        result.remove(EXCEPTION_ID);
        AttributeText.normalize(result);
        return result;
    }
}
