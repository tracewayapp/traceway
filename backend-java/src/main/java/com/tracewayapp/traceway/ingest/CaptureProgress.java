package com.tracewayapp.traceway.ingest;

import com.fasterxml.jackson.core.type.TypeReference;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.util.GoStrings;
import com.tracewayapp.traceway.util.Uuids;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;

/** Tells remote SDK config which on-demand captures an upload carried data for. */
public final class CaptureProgress {
    public static final String IDS_ATTRIBUTE = "traceway.capture.ids";

    private static final int MAX_ATTRIBUTE_BYTES = 4096;
    private static final int MAX_CAPTURES = 20;

    private static volatile BiConsumer<UUID, UUID> onReceived = (projectId, captureId) -> { };

    private CaptureProgress() {}

    /** Registers who notes that a project's capture has received data. It runs on the request and must not block. */
    public static void onDataReceived(BiConsumer<UUID, UUID> listener) {
        onReceived = listener;
    }

    /** Reads the capture ids of the stored rows, JSON lists as the SDK writes them. */
    public static void dataReceived(UUID projectId, Collection<String> attributes) {
        Set<UUID> captures = new LinkedHashSet<>();
        for (String ids : attributes) {
            for (String id : parse(ids)) {
                UUID capture = captures.size() >= MAX_CAPTURES ? null : Uuids.parse(id);
                if (capture != null) {
                    captures.add(capture);
                }
            }
        }
        captures.forEach(capture -> onReceived.accept(projectId, capture));
    }

    private static List<String> parse(String ids) {
        if (ids.isEmpty() || GoStrings.utf8Length(ids) > MAX_ATTRIBUTE_BYTES) {
            return List.of();
        }
        try {
            List<String> parsed = GoJson.decode(ids.getBytes(StandardCharsets.UTF_8), new TypeReference<List<String>>() {});
            return parsed == null ? List.of() : parsed.stream().map(id -> id == null ? "" : id).toList();
        } catch (IOException e) {
            return List.of();
        }
    }
}
