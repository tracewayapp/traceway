package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import com.tracewayapp.traceway.util.GoQuote;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** The window a tool reads. */
@ToolInput
record TimeRangeIn(
        @Description("""
                Relative window ending now, like 30m, 1h, 24h, 7d. Units s/m/h and integer d only: no 1w, no 7d2h. \
                Default 1h. Mutually exclusive with from/to.""")
        String since,
        @Description("Window start, RFC3339 like 2026-06-23T14:00:00Z. Requires to.") String from,
        @Description("Window end, RFC3339. Requires from.") String to) {

    private static final long DAY = 24 * SinceDuration.HOUR;

    record Window(OffsetDateTime from, OffsetDateTime to) {}

    Window resolve() throws ToolException {
        try {
            return window();
        } catch (IllegalArgumentException | DateTimeException e) {
            throw ToolException.usage("invalid time range: " + e.getMessage() + ". Use since like 30m, 1h, 7d"
                    + " (units s/m/h and integer d only), or from+to as RFC3339; not both");
        }
    }

    private Window window() {
        if (!since.isEmpty() && !(from.isEmpty() && to.isEmpty())) {
            throw new IllegalArgumentException("since cannot be combined with from/to");
        }
        if (from.isEmpty() != to.isEmpty()) {
            throw new IllegalArgumentException("from and to must be used together");
        }
        if (from.isEmpty()) {
            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
            return new Window(now.minusNanos(since.isEmpty() ? SinceDuration.HOUR : sinceNanos()), now);
        }
        Window window = new Window(time("from", from), time("to", to));
        if (window.to.isBefore(window.from)) {
            throw new IllegalArgumentException("from must not be after to");
        }
        return window;
    }

    private static OffsetDateTime time(String parameter, String value) {
        try {
            return GoJson.parseTime(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(parameter + ": " + e.getMessage(), e);
        }
    }

    private long sinceNanos() {
        String quoted = "since: invalid duration " + GoQuote.quote(since);
        if (since.endsWith("d")) {
            long days;
            try {
                days = Long.parseLong(since.substring(0, since.length() - 1));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(quoted, e);
            }
            if (days <= 0) {
                throw new IllegalArgumentException(quoted + ": must be positive");
            }
            return days * DAY;
        }
        long nanos;
        try {
            nanos = SinceDuration.parse(since);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("since: " + e.getMessage(), e);
        }
        if (nanos < 0) {
            throw new IllegalArgumentException(quoted + ": must not be negative");
        }
        return nanos;
    }
}
