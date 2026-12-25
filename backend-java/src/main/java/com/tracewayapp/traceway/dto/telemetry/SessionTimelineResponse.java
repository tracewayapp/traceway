package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.models.telemetry.SessionRequest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What a session did, as the log and action rows the replay player shows.
 *
 * @param truncated there was more in the time range than one read returns
 */
public record SessionTimelineResponse(List<Line> logs, List<Action> actions, boolean truncated) {
    private static final int SPAN_ERROR = 2;

    public record Line(String type, Instant timestamp, String level, String message) {
        public static Line of(LogRecord record, String level, String message) {
            return new Line("log", record.timestamp(), level, message);
        }
    }

    public record Action(String type, Instant timestamp, @OmitEmpty String method, @OmitEmpty String url,
                  @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Long durationMs,
                  @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Integer statusCode, @OmitEmpty String error,
                  @OmitEmpty String traceId, @OmitEmpty String spanId, @OmitEmpty String action, @OmitEmpty String from,
                  @OmitEmpty String to, @OmitEmpty String route, @OmitEmpty String category, @OmitEmpty String name,
                  @JsonInclude(JsonInclude.Include.NON_EMPTY) @Nullable Map<String, ?> data) {

        public static Action custom(LogRecord record, String category, String name, Map<String, ?> data) {
            return new Action("custom", record.timestamp(), "", "", null, null, "", "", "", "", "", "", "", category, name, data);
        }

        public static Action navigation(LogRecord record, String action, String from, String to, String route) {
            return new Action("navigation", record.timestamp(), "", "", null, null, "", "", "", action, from, to, route, "", "",
                    null);
        }

        public static Action network(SessionRequest request) {
            Integer status = status(request.httpStatus());
            String error = request.errorType();
            if (error.isEmpty() && status == null && request.statusCode() == SPAN_ERROR) {
                error = "failed";
            }
            return new Action("network", request.startTime(), request.method().isEmpty() ? request.name() : request.method(),
                    request.url(), request.duration() / 1_000_000, status, error, request.traceId(), request.spanId(), "", "", "",
                    "", "", "", null);
        }

        private static @Nullable Integer status(String text) {
            try {
                return Integer.valueOf(text);
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }
}
