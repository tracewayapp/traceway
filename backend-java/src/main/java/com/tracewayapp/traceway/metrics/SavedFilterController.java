package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Saved filters of the logs and spans pages. */
@Singleton
public final class SavedFilterController {
    /**
     * The URL parameters a saved filter keeps. Anything else, such as the project id, is dropped, so applying a filter never
     * moves the user to another project.
     */
    private static final Map<String, Set<String>> PAGE_PARAMS = Map.of(
            "logs", Set.of("preset", "from", "to", "search", "searchType", "minSeverity", "service", "traceId", "spanId",
                    "scopeName", "body", "attr", "chart", "chartView", "chartAgg"),
            "spans", Set.of("preset", "from", "to", "name", "service", "kind", "status", "minMs", "maxMs", "trace", "attr",
                    "chart", "chartView", "chartAgg"));
    private static final int MAX_PER_PAGE = 100;
    private static final int MAX_NAME_LENGTH = 100;
    private static final int MAX_QUERY_LENGTH = 8 * 1024;

    private final SavedFilterRepository savedFilterRepository;

    @Inject
    SavedFilterController(SavedFilterRepository savedFilterRepository) {
        this.savedFilterRepository = savedFilterRepository;
    }

    record CreateRequest(String page, String name, String query) {}

    record UpdateRequest(@Nullable String name, @Nullable String query) {}

    public void list(Ctx c) {
        String page = c.query("page");
        requirePage(page, 400);
        c.json(200, GoJson.h("data", listed(c, AuthContext.projectId(c), page)));
    }

    private List<SavedFilter.Listed> listed(Ctx c, UUID projectId, String page) {
        return Failed.to("list saved filters", () -> savedFilterRepository.list(Db.tx(c), projectId, page));
    }

    public void create(Ctx c) {
        CreateRequest req = Bodies.bind(c, CreateRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        requirePage(req.page, 422);
        String name = validName(req.name);
        String query = canonicalQuery(req.page, req.query);
        UUID projectId = AuthContext.projectId(c);
        List<SavedFilter.Listed> existing = listed(c, projectId, req.page);
        if (existing.size() >= MAX_PER_PAGE) {
            throw HttpException.invalid("A project can have at most 100 saved filters per page");
        }
        requireFreeName(existing, name, 0);
        Instant now = now();
        SavedFilter filter = new SavedFilter(0, projectId, req.page, name, query, AuthContext.userId(c), now, now);
        c.json(201, filter.withId(Failed.to("create saved filter",
                () -> savedFilterRepository.create(Db.tx(c), filter))));
    }

    public void update(Ctx c) {
        int id = id(c);
        UpdateRequest req = Bodies.bind(c, UpdateRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        SavedFilter filter = find(c, id);
        String name = filter.name();
        if (req.name != null) {
            name = validName(req.name);
            requireFreeName(listed(c, filter.projectId(), filter.page()), name, id);
        }
        String query = req.query == null ? filter.query() : canonicalQuery(filter.page(), req.query);
        SavedFilter edited = filter.edited(name, query, now());
        Failed.to("update saved filter", () -> savedFilterRepository.update(Db.tx(c), edited));
        c.json(200, edited);
    }

    public void delete(Ctx c) {
        SavedFilter filter = find(c, id(c));
        Failed.to("delete saved filter", () -> savedFilterRepository.delete(Db.tx(c), filter.projectId(), filter.id()));
        c.json(200, GoJson.object());
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static int id(Ctx c) {
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            throw HttpException.badRequest("Invalid saved filter id");
        }
        return id;
    }

    private SavedFilter find(Ctx c, int id) {
        return Failed.to("load saved filter", () -> savedFilterRepository.find(Db.tx(c), AuthContext.projectId(c), id))
                .orElseThrow(() -> HttpException.notFound("Saved filter not found"));
    }

    private static void requirePage(String page, int status) {
        if (!PAGE_PARAMS.containsKey(page)) {
            throw new HttpException(status, "page must be logs or spans");
        }
    }

    private static String validName(String raw) {
        String name = GoStrings.trimSpace(raw);
        if (name.isEmpty()) {
            throw HttpException.invalid("Name is required");
        }
        if (GoFormat.runeCount(name) > MAX_NAME_LENGTH) {
            throw HttpException.invalid("Name must be at most 100 characters");
        }
        return name;
    }

    /** Ignoring case, so "Slow requests" and "slow requests" cannot both appear in the menu. */
    private static void requireFreeName(List<SavedFilter.Listed> existing, String name, int exceptId) {
        if (existing.stream().anyMatch(f -> f.id() != exceptId && f.name().equalsIgnoreCase(name))) {
            throw HttpException.invalid("A saved filter with this name already exists");
        }
    }

    /** The parameters the page knows, in a stable order. */
    static String canonicalQuery(String page, String raw) {
        String text = GoStrings.trimSpace(raw);
        text = text.startsWith("?") ? text.substring(1) : text;
        requireParseable(text);
        Map<String, List<String>> kept = new TreeMap<>();
        GoUrl.parseQuery(text).forEach((key, values) -> {
            List<String> present = values.stream().filter(v -> !v.isEmpty()).toList();
            if (PAGE_PARAMS.get(page).contains(key) && !present.isEmpty()) {
                kept.put(key, present);
            }
        });
        if (kept.isEmpty()) {
            throw HttpException.invalid("There is nothing to save: add a filter, a search or a chart first");
        }
        String query = GoUrl.encodeQuery(kept);
        if (query.length() > MAX_QUERY_LENGTH) {
            throw HttpException.invalid("These filters are too long to save (at most 8 KB)");
        }
        return query;
    }

    private static void requireParseable(String query) {
        try {
            if (query.indexOf(';') < 0) {
                GoUrl.queryUnescape(query);
                return;
            }
        } catch (GoUrl.EscapeException e) {
            // Refused below.
        }
        throw HttpException.invalid("Query is not a valid URL query string");
    }
}
