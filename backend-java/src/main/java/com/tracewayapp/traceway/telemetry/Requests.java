package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.telemetry.read.AttributeFilter;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.util.Pagination;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** What the telemetry endpoints share in reading a request and writing an answer. */
final class Requests {
    private Requests() {}

    /** Go's zero {@code time.Time}, which a request that leaves a time out asks with. */
    static final Instant ZERO_TIME = Instant.parse("0001-01-01T00:00:00Z");

    private record Moment(Instant recordedAt, Instant startedAt) {}

    /** The body, or null after answering that it could not be read. */
    static <T> T bind(Ctx c, Class<T> type) {
        try {
            return c.bindJson(type);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, e.getMessage());
            return null;
        }
    }

    static Instant orZero(Instant time) {
        return time == null ? ZERO_TIME : time;
    }

    /** Fails the {@code min=1} rules, as the zero struct of a request without a pagination does. */
    static Pagination.Body orInvalid(Pagination.Body pagination) {
        return pagination == null ? new Pagination.Body(0, 0) : pagination;
    }

    /**
     * Finds a row near the time the body names ({@code recordedAt} or {@code startedAt}), then anywhere. The time only makes
     * the lookup cheap, so a body that cannot be read counts as none.
     */
    static <T> Optional<T> findNear(Ctx c, Function<Instant, Optional<T>> find) {
        Instant at = null;
        try {
            Moment moment = c.bindJson(Moment.class);
            at = moment.recordedAt() == null ? moment.startedAt() : moment.recordedAt();
        } catch (Binder.BindException e) {
            // Looked up without a time.
        }
        return findNear(at, find);
    }

    static <T> Optional<T> findNear(Instant at, Function<Instant, Optional<T>> find) {
        Optional<T> found = find.apply(at);
        return found.isEmpty() && at != null ? find.apply(null) : found;
    }

    /** A name in the query string, which clients escape twice; null after answering that it is missing. */
    static String requiredName(Ctx c, String parameter) {
        String name = c.query(parameter);
        if (name.isEmpty()) {
            c.json(400, GoJson.error(parameter + " is required"));
            return null;
        }
        try {
            return GoUrl.pathUnescape(name);
        } catch (GoUrl.EscapeException e) {
            return name;
        }
    }

    /** An RFC 3339 time, null for anything else. */
    static Instant time(String text) {
        try {
            return GoJson.parseTime(text).toInstant();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static List<AttributeFilter> withKeys(List<AttributeFilter> filters) {
        return filters == null ? List.of() : filters.stream().filter(filter -> !filter.key().isEmpty()).toList();
    }

    /** The length of a time range as spans carry it. */
    static long seconds(Instant from, Instant to) {
        Duration range = Duration.between(from, to);
        return (long) Math.rint(range.getSeconds() + range.getNano() / 1e9);
    }

    static Page.Request page(Pagination.Body pagination) {
        return new Page.Request(pagination.page(), pagination.pageSize());
    }

    static Pagination.Info pagination(Page.Request page, long total) {
        return Pagination.of(page.number(), page.size(), total);
    }

    static <T> Pagination.Response<T> answer(Page<T> rows, Page.Request page) {
        return new Pagination.Response<>(rows.rows(), pagination(page, rows.total()));
    }

    /** RFC 3339 to the second, as the detail pages send the times of exceptions. */
    static String seconds(Instant time) {
        return time.truncatedTo(ChronoUnit.SECONDS).toString();
    }
}
