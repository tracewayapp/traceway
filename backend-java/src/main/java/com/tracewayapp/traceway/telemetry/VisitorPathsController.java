package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.telemetry.read.AttributeFilter;
import com.tracewayapp.traceway.telemetry.read.DeadlineExceededException;
import com.tracewayapp.traceway.telemetry.read.LogReads;
import com.tracewayapp.traceway.telemetry.read.ReadDeadline;
import com.tracewayapp.traceway.telemetry.read.VisitorPaths;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** {@code visitor_paths.controller.go}: the routes the sessions of a browser project move through. */
@Singleton
final class VisitorPathsController {
    private static final Duration MAX_PERIOD = Duration.ofDays(90);
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    private final LogReads logReads;

    @Inject
    VisitorPathsController(LogReads logReads) {
        this.logReads = logReads;
    }

    private static final class InvalidQueryException extends Exception {
        final int status;

        InvalidQueryException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    void get(Ctx c) {
        try {
            VisitorPaths.Query query = query(c);
            c.json(200, ReadDeadline.within(TIMEOUT, () -> logReads.visitorPaths(query)));
        } catch (InvalidQueryException e) {
            c.json(e.status, GoJson.error(e.getMessage()));
        } catch (VisitorPaths.TooMuchDataException | DeadlineExceededException e) {
            c.json(422, GoJson.error("The selected period has too much data to load. Choose a shorter period."));
        }
    }

    private static VisitorPaths.Query query(Ctx c) throws InvalidQueryException {
        Instant from = Requests.time(c.query("from"));
        Instant to = Requests.time(c.query("to"));
        if (from == null || to == null || !from.isBefore(to)) {
            throw new InvalidQueryException(400, "from and to must be RFC 3339 times, from before to");
        }
        if (Duration.between(from, to).compareTo(MAX_PERIOD) > 0) {
            throw new InvalidQueryException(422, "Choose a period of 90 days or less.");
        }
        int maxSteps = switch (c.query("depth")) {
            case "", "5" -> 5;
            case "10" -> 10;
            case "20" -> 20;
            case "all" -> Integer.MAX_VALUE;
            default -> throw new InvalidQueryException(400, "Choose a depth of 5, 10, 20, or all.");
        };
        return new VisitorPaths.Query(AuthContext.projectId(c), from, to, filters(c), maxSteps, suggest(c));
    }

    private static List<AttributeFilter> filters(Ctx c) throws InvalidQueryException {
        List<AttributeFilter> filters = new ArrayList<>();
        String event = GoStrings.trimSpace(c.query("event"));
        if (!event.isEmpty()) {
            filters.add(new AttributeFilter("event.name", event, false, false));
        }
        List<String> texts = c.queryArray("filter");
        if (texts.size() + filters.size() > VisitorPaths.MAX_FILTERS) {
            throw new InvalidQueryException(400, "Choose at most 16 session filters.");
        }
        for (String text : texts) {
            AttributeFilter filter;
            try {
                filter = GoJson.decode(text, AttributeFilter.class);
            } catch (IOException e) {
                filter = null;
            }
            if (filter == null || GoStrings.trimSpace(filter.key()).isEmpty()) {
                throw new InvalidQueryException(400, "Each filter needs an attribute key.");
            }
            filters.add(filter);
        }
        return filters;
    }

    private static VisitorPaths.Suggest suggest(Ctx c) throws InvalidQueryException {
        return switch (c.query("suggest")) {
            case "" -> null;
            case "keys" -> new VisitorPaths.Suggest("", "");
            case "values" -> {
                String key = GoStrings.trimSpace(c.query("key"));
                if (key.isEmpty()) {
                    throw new InvalidQueryException(400, "Choose an attribute key.");
                }
                yield new VisitorPaths.Suggest(key, GoStrings.toLower(c.query("search")));
            }
            default -> throw new InvalidQueryException(400, "Choose key or value suggestions.");
        };
    }
}
