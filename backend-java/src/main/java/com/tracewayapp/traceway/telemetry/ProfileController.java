package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.profiling.FlameGraph;
import com.tracewayapp.traceway.profiling.LabelAllowlist;
import com.tracewayapp.traceway.profiling.TopFunctions;
import com.tracewayapp.traceway.profiling.pprof.PprofWriter;
import com.tracewayapp.traceway.projects.ProjectCache;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.telemetry.read.ProfileReads.Buckets;
import com.tracewayapp.traceway.telemetry.read.ProfileReads.Range;
import com.tracewayapp.traceway.telemetry.read.ProfileReads.Selection;
import com.tracewayapp.traceway.telemetry.read.ProfileReads.StackValue;
import com.tracewayapp.traceway.telemetry.read.ProfileReads;
import com.tracewayapp.traceway.telemetry.read.SortOrder;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.util.GoStrings;
import com.tracewayapp.traceway.util.Pagination;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** {@code profile.controller.go}. */
@Singleton
final class ProfileController {
    private static final int MAX_NAME_LENGTH = 200;
    private static final int MAX_LABEL_KEY_LENGTH = 100;
    /** The types of a service are looked for this far back, so a short range does not empty the picker. */
    private static final Duration TYPES_LOOKBACK = Duration.ofDays(30);
    private static final int USUAL_FUNCTIONS = 25;
    private static final int MAX_FUNCTIONS = 200;

    private final ProfileReads profileReads;
    private final ProjectCache projectCache;

    @Inject
    ProfileController(ProfileReads profileReads, ProjectCache projectCache) {
        this.profileReads = profileReads;
        this.projectCache = projectCache;
    }

    record ProfileGroupedRequest(Instant fromDate, Instant toDate, String orderBy, String sortDirection, String search,
            Pagination.Body pagination) {
        ProfileGroupedRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = Requests.orInvalid(pagination);
        }
    }

    record ProfileTypesRequest(Instant fromDate, Instant toDate, String serviceName) {
        ProfileTypesRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
        }
    }

    record ProfileRangeRequest(Instant fromDate, Instant toDate, String serviceName, String type) {
        ProfileRangeRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
        }
    }

    /** The samples every chart is drawn from. */
    private interface Chart {
        Instant fromDate();

        Instant toDate();

        String serviceName();

        String type();

        boolean isGauge();

        Map<String, String> labels();

        String appVersion();

        String serverName();

        default boolean isComplete() {
            return !serviceName().isEmpty() && !type().isEmpty();
        }

        default Selection selection(Ctx c) {
            Window window = new Window(AuthContext.projectId(c), fromDate(), toDate());
            return new Selection(new Range(window, serviceName(), type()), isGauge(), labels(), appVersion(), serverName());
        }
    }

    record ProfileSeriesRequest(Instant fromDate, Instant toDate, String serviceName, String type, boolean isGauge,
            int intervalMinutes, Map<String, String> labels, String appVersion, String serverName, boolean normalize)
            implements Chart {
        ProfileSeriesRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            labels = orNone(labels);
        }
    }

    record ProfileSeriesBreakdownRequest(Instant fromDate, Instant toDate, String serviceName, String type, boolean isGauge,
            int intervalMinutes, Map<String, String> labels, String appVersion, String serverName, boolean normalize,
            String dimension, int limit) implements Chart {
        ProfileSeriesBreakdownRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            labels = orNone(labels);
        }

        @Override
        public boolean isComplete() {
            return Chart.super.isComplete() && !dimension.isEmpty();
        }
    }

    record ProfileFlameGraphRequest(Instant fromDate, Instant toDate, String serviceName, String type, String unit,
            boolean isGauge, Map<String, String> labels, String appVersion, String serverName) implements Chart {
        ProfileFlameGraphRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            labels = orNone(labels);
        }
    }

    record ProfileTopFunctionsRequest(Instant fromDate, Instant toDate, String serviceName, String type, boolean isGauge,
            Map<String, String> labels, int limit, String appVersion, String serverName) implements Chart {
        ProfileTopFunctionsRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            labels = orNone(labels);
        }
    }

    private static Map<String, String> orNone(Map<String, String> labels) {
        return labels == null ? Map.of() : labels;
    }

    void grouped(Ctx c) {
        ProfileGroupedRequest request = Requests.bind(c, ProfileGroupedRequest.class);
        if (request == null) {
            return;
        }
        String search = GoStrings.trimSpace(request.search);
        Page.Request page = Requests.page(request.pagination);
        c.json(200, Requests.answer(profileReads.grouped(
                new Window(AuthContext.projectId(c), request.fromDate, request.toDate), isLonger(search, MAX_NAME_LENGTH) ? "" : search,
                page, new SortOrder(request.orderBy, request.sortDirection)), page));
    }

    void types(Ctx c) {
        ProfileTypesRequest request = Requests.bind(c, ProfileTypesRequest.class);
        if (request == null) {
            return;
        }
        if (request.serviceName.isEmpty()) {
            c.json(400, GoJson.error("serviceName is required"));
            return;
        }
        Instant from = request.fromDate;
        if (!request.toDate.equals(Requests.ZERO_TIME)) {
            Instant lookback = request.toDate.minus(TYPES_LOOKBACK);
            from = from.isBefore(lookback) ? from : lookback;
        }
        c.json(200, profileReads.types(new Window(AuthContext.projectId(c), from, request.toDate), request.serviceName));
    }

    void dimensions(Ctx c) {
        Range range = range(c);
        if (range != null) {
            c.json(200, profileReads.dimensions(range));
        }
    }

    void labels(Ctx c) {
        Range range = range(c);
        if (range != null) {
            c.json(200, profileReads.labels(range, allowlist(c).keys()));
        }
    }

    /** Null after answering what is wrong with the request. */
    private static Range range(Ctx c) {
        ProfileRangeRequest request = Requests.bind(c, ProfileRangeRequest.class);
        if (request == null) {
            return null;
        }
        if (request.serviceName.isEmpty() || request.type.isEmpty()) {
            c.json(400, GoJson.error("serviceName and type are required"));
            return null;
        }
        return new Range(new Window(AuthContext.projectId(c), request.fromDate, request.toDate), request.serviceName, request.type);
    }

    void series(Ctx c) {
        chart(c, ProfileSeriesRequest.class, (request, selection) ->
                c.json(200, profileReads.series(selection, new Buckets(request.intervalMinutes, request.normalize))));
    }

    void breakdown(Ctx c) {
        chart(c, ProfileSeriesBreakdownRequest.class, (request, selection) -> c.json(200, profileReads.breakdown(selection,
                new Buckets(request.intervalMinutes, request.normalize), request.dimension, request.limit)));
    }

    void flameGraph(Ctx c) {
        chart(c, ProfileFlameGraphRequest.class, (request, selection) ->
                c.json(200, FlameGraph.fold(profileReads.stacks(selection))));
    }

    void topFunctions(Ctx c) {
        chart(c, ProfileTopFunctionsRequest.class, (request, selection) -> {
            int limit = request.limit <= 0 ? USUAL_FUNCTIONS : Math.min(request.limit, MAX_FUNCTIONS);
            c.json(200, TopFunctions.of(profileReads.stacks(selection), limit));
        });
    }

    void download(Ctx c) {
        chart(c, ProfileFlameGraphRequest.class, (request, selection) -> {
            List<StackValue> stacks = profileReads.stacks(selection);
            if (stacks.isEmpty()) {
                c.json(404, GoJson.error("no profile data for the selected range"));
                return;
            }
            c.header("Content-Disposition",
                    "attachment; filename=\"" + fileName(request.serviceName) + "-" + fileName(request.type) + ".pprof\"");
            c.data(200, "application/octet-stream", PprofWriter.write(request.type, request.unit, stacks));
        });
    }

    private static String fileName(String name) {
        return name.replaceAll("[^a-zA-Z0-9_-]", "_");
    }

    /** Reads a chart's request and answers what is wrong with it, or draws the chart. */
    private <T extends Chart> void chart(Ctx c, Class<T> type, BiConsumer<T, Selection> draw) {
        T request = Requests.bind(c, type);
        if (request == null) {
            return;
        }
        if (!request.isComplete()) {
            c.json(400, GoJson.error(type == ProfileSeriesBreakdownRequest.class
                    ? "serviceName, type and dimension are required" : "serviceName and type are required"));
        } else if (!areAllowed(c, request.labels())) {
            c.json(400, GoJson.error("label filter key is not in the project's profile label allowlist"));
        } else if (isLonger(request.appVersion(), MAX_NAME_LENGTH) || isLonger(request.serverName(), MAX_NAME_LENGTH)) {
            c.json(400, GoJson.error("appVersion and serverName must be at most 200 characters"));
        } else {
            draw.accept(request, request.selection(c));
        }
    }

    private boolean areAllowed(Ctx c, Map<String, String> labels) {
        return labels.isEmpty() || labels.keySet().stream()
                .allMatch(key -> !isLonger(key, MAX_LABEL_KEY_LENGTH) && allowlist(c).allows(key));
    }

    private LabelAllowlist allowlist(Ctx c) {
        return LabelAllowlist.of(projectCache.getById(AuthContext.projectId(c)));
    }

    private static boolean isLonger(String text, int characters) {
        return text.codePointCount(0, text.length()) > characters;
    }
}
