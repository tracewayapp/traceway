package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.dto.telemetry.VisitorPathsRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.telemetry.VisitorPaths;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import com.tracewayapp.traceway.repositories.telemetry.DeadlineExceededException;
import com.tracewayapp.traceway.repositories.telemetry.LogReads;
import com.tracewayapp.traceway.repositories.telemetry.ReadDeadline;
import com.tracewayapp.traceway.repositories.telemetry.VisitorPathQuery;
import com.tracewayapp.traceway.util.Strings;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/** The routes the sessions of a browser project move through. */
@Service
public class VisitorPathService {
    private static final Duration MAX_PERIOD = Duration.ofDays(90);
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_FILTERS = 16;

    private final LogReads logReads;

    VisitorPathService(LogReads logReads) {
        this.logReads = logReads;
    }

    public VisitorPaths get(UUID projectId, VisitorPathsRequest request) {
        VisitorPathQuery query = query(projectId, request);
        try {
            return ReadDeadline.within(TIMEOUT, () -> logReads.visitorPaths(query));
        } catch (VisitorPathQuery.TooMuchDataException | DeadlineExceededException e) {
            throw ApiException.invalid("The selected period has too much data to load. Choose a shorter period.");
        }
    }

    private static VisitorPathQuery query(UUID projectId, VisitorPathsRequest request) {
        if (request.from() == null || request.to() == null || !request.from().isBefore(request.to())) {
            throw ApiException.badRequest("from and to must be RFC 3339 times, from before to");
        }
        if (Duration.between(request.from(), request.to()).compareTo(MAX_PERIOD) > 0) {
            throw ApiException.invalid("Choose a period of 90 days or less.");
        }
        int maxSteps = switch (request.depth()) {
            case "", "5" -> 5;
            case "10" -> 10;
            case "20" -> 20;
            case "all" -> Integer.MAX_VALUE;
            default -> throw ApiException.badRequest("Choose a depth of 5, 10, 20, or all.");
        };
        return new VisitorPathQuery(projectId, request.from(), request.to(), filters(request), maxSteps, suggest(request));
    }

    private static List<AttributeFilter> filters(VisitorPathsRequest request) {
        List<AttributeFilter> filters = new ArrayList<>();
        String event = Strings.trimSpace(request.event());
        if (!event.isEmpty()) {
            filters.add(new AttributeFilter(VisitorPathQuery.EVENT_NAME, event, false, false));
        }
        if (request.filters().size() + filters.size() > MAX_FILTERS) {
            throw ApiException.badRequest("Choose at most " + MAX_FILTERS + " session filters.");
        }
        request.filters().forEach(text -> filters.add(filter(text)));
        return filters;
    }

    private static AttributeFilter filter(String json) {
        AttributeFilter filter = null;
        try {
            filter = Json.decode(json, AttributeFilter.class);
        } catch (JacksonException e) {
            // Refused below, like one that names no attribute.
        }
        if (filter == null || Strings.trimSpace(filter.key()).isEmpty()) {
            throw ApiException.badRequest("Each filter needs an attribute key.");
        }
        return filter;
    }

    private static VisitorPathQuery.@Nullable Suggest suggest(VisitorPathsRequest request) {
        return switch (request.suggest()) {
            case "" -> null;
            case "keys" -> new VisitorPathQuery.Suggest("", "");
            case "values" -> {
                String key = Strings.trimSpace(request.key());
                if (key.isEmpty()) {
                    throw ApiException.badRequest("Choose an attribute key.");
                }
                yield new VisitorPathQuery.Suggest(key, Strings.toLower(request.search()));
            }
            default -> throw ApiException.badRequest("Choose key or value suggestions.");
        };
    }
}
