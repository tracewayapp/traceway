package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.oncall.Pager;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.util.Pagination;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/** {@code exception_stack_trace.controller.go}: issues and their occurrences. */
@Singleton
final class IssueController {
    private static final int MAX_BULK = 100;
    private static final long MAX_BODY_BYTES = 256 << 10;
    private static final Page.Request DEFAULT_PAGE = new Page.Request(1, 20);

    private final ExceptionReads exceptionReads;
    private final Db db;
    private final Pager pager;
    private final Recordings recordings;
    private final ExceptionOwners exceptionOwners;

    @Inject
    IssueController(ExceptionReads exceptionReads, Db db, Pager pager, Recordings recordings, ExceptionOwners exceptionOwners) {
        this.exceptionReads = exceptionReads;
        this.db = db;
        this.pager = pager;
        this.recordings = recordings;
        this.exceptionOwners = exceptionOwners;
    }

    record ExceptionSearchRequest(Instant fromDate, Instant toDate, String orderBy, Pagination.Body pagination, String search,
                                  String searchType, boolean includeArchived) {
        ExceptionSearchRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = Requests.orInvalid(pagination);
        }
    }

    record ExceptionDetailRequest(Pagination.Body pagination) {
        ExceptionDetailRequest {
            pagination = Requests.orInvalid(pagination);
        }
    }

    record ArchiveRequest(List<String> hashes, boolean resolvePages) {}

    /** @param sessionId the session the newest occurrence happened in, whose whole recording the page links to */
    record Detail(ExceptionReads.Group group, List<ExceptionStackTrace> occurrences, Pagination.Info pagination,
                  @OmitEmpty Recordings.Recording sessionRecording, @OmitEmpty ExceptionOwner relatedEntity,
                  @OmitEmpty UUID sessionId) {}

    void grouped(Ctx c) {
        ExceptionSearchRequest request = Requests.bind(c, ExceptionSearchRequest.class);
        if (request == null) {
            return;
        }
        UUID projectId = AuthContext.projectId(c);
        Page.Request page = Requests.page(request.pagination);
        Page<ExceptionReads.Group> issues = Failed.within("loading grouped exceptions", "error loading exceptions",
                () -> exceptionReads.grouped(new Window(projectId, request.fromDate, request.toDate),
                        new ExceptionReads.Search(request.search, request.searchType, request.includeArchived), page,
                        request.orderBy));
        List<ExceptionReads.Group> rows = issues.rows();
        if (rows != null && !rows.isEmpty()) {
            Instant now = Instant.now();
            List<String> hashes = rows.stream().map(ExceptionReads.Group::exceptionHash).toList();
            Map<String, List<ExceptionReads.TrendPoint>> trends = Failed.within("loading hourly trends", "error loading trends",
                    () -> exceptionReads.hourlyTrends(new Window(projectId, now.minus(Duration.ofHours(24)), now), hashes));
            rows = rows.stream().map(issue -> issue.withTrend(trends.getOrDefault(issue.exceptionHash(), List.of()))).toList();
        }
        c.json(200, new Pagination.Response<>(rows, Requests.pagination(page, issues.total())));
    }

    void byHash(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        String hash = c.param("hash");
        if (hash.isEmpty()) {
            c.json(400, GoJson.error("exception hash is required"));
            return;
        }
        Page.Request page = detailPage(c);
        Optional<ExceptionReads.Occurrences> found = Failed.within("loading exception by hash", "error loading the group",
                () -> exceptionReads.ofHash(projectId, hash, page));
        if (found.isEmpty()) {
            c.json(404, GoJson.error("Exception not found"));
            return;
        }
        ExceptionReads.Group group = found.get().group();
        List<ExceptionStackTrace> rows = found.get().rows();
        Pagination.Info pagination = Requests.pagination(page, group.count());
        if (rows == null || rows.isEmpty()) {
            c.json(200, new Detail(group, rows, pagination, null, null, null));
            return;
        }
        ExceptionStackTrace newest = rows.getFirst();
        c.json(200, new Detail(group, rows, pagination, recordings.ofException(projectId, newest.id()), exceptionOwners
                .of(newest),
                newest.sessionId()));
    }

    private static Page.Request detailPage(Ctx c) {
        try {
            return Requests.page(c.bindJson(ExceptionDetailRequest.class).pagination);
        } catch (Binder.BindException e) {
            return DEFAULT_PAGE;
        }
    }

    void byId(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        UUID id = Uuids.parse(c.param("exceptionId"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid exception id"));
            return;
        }
        Optional<ExceptionStackTrace> found = Failed.within("loading exception by id", "error loading the exception",
                () -> Requests.findNear(c, at -> exceptionReads.find(projectId, id, at)));
        if (found.isEmpty()) {
            c.json(404, GoJson.error("Exception not found"));
            return;
        }
        ExceptionStackTrace exception = found.get();
        Map<String, Object> response = new TreeMap<>(Map.of("exception", exception));
        putIfPresent(response, "relatedEntity", exceptionOwners.of(exception));
        putIfPresent(response, "sessionRecording", recordings.ofException(projectId, id));
        putIfPresent(response, "sessionId", exception.sessionId());
        c.json(200, response);
    }

    private static void putIfPresent(Map<String, Object> response, String name, Object value) {
        if (value != null) {
            response.put(name, value);
        }
    }

    /** The request, or null after answering what is wrong with it. */
    private static ArchiveRequest bulkRequest(Ctx c, String action) {
        c.limitBody(MAX_BODY_BYTES);
        ArchiveRequest request = Requests.bind(c, ArchiveRequest.class);
        if (request == null) {
            return null;
        }
        if (request.hashes == null || request.hashes.isEmpty()) {
            c.json(400, GoJson.error("hashes array is required"));
            return null;
        }
        if (request.hashes.size() > MAX_BULK) {
            c.json(422, GoJson.error("a maximum of " + MAX_BULK + " issues can be " + action + " at once"));
            return null;
        }
        return request;
    }

    void archive(Ctx c) {
        ArchiveRequest request = bulkRequest(c, "archived");
        if (request == null) {
            return;
        }
        UUID projectId = AuthContext.projectId(c);
        exceptionReads.archive(projectId, request.hashes);
        int resolved = request.resolvePages
                ? db.transaction(tx -> pager.resolveIssuePages(tx, projectId, request.hashes, AuthContext.userId(c))) : 0;
        c.json(200, GoJson.h("archived", request.hashes.size(), "resolvedPages", resolved));
    }

    void unarchive(Ctx c) {
        ArchiveRequest request = bulkRequest(c, "unarchived");
        if (request != null) {
            exceptionReads.unarchive(AuthContext.projectId(c), request.hashes);
            c.json(200, GoJson.h("unarchived", request.hashes.size()));
        }
    }
}
