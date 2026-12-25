package com.tracewayapp.traceway.services.ingest;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.sdkconfig.CaptureStage;
import com.tracewayapp.traceway.services.sdkconfig.CaptureProgressRecorder;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.Uuids;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

/** Tells remote SDK config which on-demand captures an upload carried data for. */
@Service
public class CaptureProgress {
    public static final String IDS_ATTRIBUTE = "traceway.capture.ids";

    private static final int MAX_ATTRIBUTE_BYTES = 4096;
    private static final int MAX_CAPTURES = 20;

    private final CaptureProgressRecorder captureProgressRecorder;

    CaptureProgress(CaptureProgressRecorder captureProgressRecorder) {
        this.captureProgressRecorder = captureProgressRecorder;
    }

    /** Reads the capture ids of the stored rows, JSON lists as the SDK writes them. */
    public void dataReceived(UUID projectId, Collection<String> attributes) {
        Set<UUID> captures = new LinkedHashSet<>();
        for (String ids : attributes) {
            for (String id : parse(ids)) {
                UUID capture = captures.size() >= MAX_CAPTURES ? null : Uuids.parse(id);
                if (capture != null) {
                    captures.add(capture);
                }
            }
        }
        captures.forEach(capture -> captureProgressRecorder.mark(projectId, capture, CaptureStage.RECEIVED));
    }

    private static List<String> parse(String ids) {
        if (ids.isEmpty() || Strings.utf8Length(ids) > MAX_ATTRIBUTE_BYTES) {
            return List.of();
        }
        try {
            List<String> parsed = Json.decode(ids.getBytes(StandardCharsets.UTF_8), new TypeReference<List<String>>() {});
            return parsed == null ? List.of() : parsed.stream().map(id -> id == null ? "" : id).toList();
        } catch (JacksonException e) {
            return List.of();
        }
    }
}
