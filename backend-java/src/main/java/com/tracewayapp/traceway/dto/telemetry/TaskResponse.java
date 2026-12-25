package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.Task;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** One run of a task; {@code duration} is in nanoseconds. */
public record TaskResponse(UUID id, UUID projectId, String taskName, long duration, Instant recordedAt, String clientIP,
        @Nullable Map<String, String> attributes, String appVersion, String serverName, String traceId, String spanId,
        @OmitEmpty String parentSpanId, boolean isRoot) {

    public static TaskResponse of(Task task) {
        return new TaskResponse(task.id(), task.projectId(), task.taskName(), task.duration(), task.recordedAt(), task.clientIP(),
                task.attributes(), task.appVersion(), task.serverName(), task.traceId(), task.spanId(), task.parentSpanId(),
                task.isRoot());
    }
}
