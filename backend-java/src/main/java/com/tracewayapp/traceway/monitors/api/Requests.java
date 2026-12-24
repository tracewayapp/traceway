package com.tracewayapp.traceway.monitors.api;

import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.http.BodyErrors;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.json.GoJson;

import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;

/** Reading paths, bodies and times; what cannot be read is a {@link HttpException}. */
final class Requests {
    private Requests() {}

    private static final Pattern RFC3339 =
            Pattern.compile("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d([.,]\\d+)?(Z|[+-]\\d\\d:\\d\\d)", Pattern.DOTALL);

    /** A positive id from the path. */
    static int id(Ctx c, String parameter, String message) {
        try {
            long id = Long.parseLong(c.param(parameter));
            if (id > 0) {
                return (int) Math.min(id, Integer.MAX_VALUE);
            }
        } catch (NumberFormatException e) {
            // Refused below.
        }
        throw HttpException.badRequest(message);
    }

    static int organizationId(Ctx c) {
        return id(c, "organizationId", "Invalid organization id");
    }

    static <T> T body(Ctx c, Class<T> type) {
        try {
            return c.bindJson(type);
        } catch (Binder.BindException e) {
            BodyErrors.Rejection unread = BodyErrors.classify(e);
            throw unread == null ? HttpException.badRequest("Invalid request body") : new HttpException(unread.status(), unread.message());
        }
    }

    /** {@code time.Parse(time.RFC3339, s)}, or the refusal. */
    static Instant time(String s, HttpException otherwise) {
        if (RFC3339.matcher(s).matches()) {
            try {
                return GoJson.parseTime(s.replace(',', '.')).toInstant();
            } catch (IllegalArgumentException e) {
                // Refused below: the digits are not a date.
            }
        }
        throw otherwise;
    }

    /** A time range, by default the last 24 hours. */
    record Range(Instant from, Instant to) {
        static Range of(String from, String to) {
            Instant now = Instant.now();
            return new Range(from.isEmpty() ? now.minus(Duration.ofHours(24)) : time(from, HttpException.badRequest("Invalid fromDate")),
                    to.isEmpty() ? now : time(to, HttpException.badRequest("Invalid toDate")));
        }
    }

    /** What Go counts as the length of a text shown to people: its characters. */
    static int characters(String s) {
        return s.codePointCount(0, s.length());
    }
}
