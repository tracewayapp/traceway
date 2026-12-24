package com.tracewayapp.traceway.telemetry.overview;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.DashboardAssignment;
import com.tracewayapp.traceway.dashboards.DashboardRepository;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.monitors.api.IncidentViews;
import com.tracewayapp.traceway.monitors.model.CheckResult;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.monitors.store.CheckIncidentRepository;
import com.tracewayapp.traceway.monitors.store.CheckResultRepository;
import com.tracewayapp.traceway.monitors.store.SyntheticCheckRepository;
import com.tracewayapp.traceway.oncall.PageController.PageResponse;
import com.tracewayapp.traceway.oncall.PageRepository;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.util.Pagination;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jdbi.v3.core.Handle;

/**
 * {@code organization_overview.controller.go}: one view over every project of an organization. The handlers that read telemetry
 * run it outside a transaction, which would hold the only connection of the SQLite main database across the projects.
 */
public final class OrganizationOverviewController {
    private OrganizationOverviewController() {}

    private static final int MAX_ISSUES = 1000;
    private static final String HOST_DASHBOARD = "traceway-otel-agent";
    private static final Duration MONITORED = Duration.ofDays(30);
    private static final Set<String> PAGE_STATUSES = Set.of("active", "open", "acknowledged", "resolved");
    private static final Instant ZERO_TIME = Instant.parse("0001-01-01T00:00:00Z");
    private static final String INVALID_BODY = "Invalid request body";

    record OrgIssuesRequest(Instant fromDate, Instant toDate, String orderBy, @Required Pagination.Body pagination, String search,
                            String searchType) {
        OrgIssuesRequest {
            fromDate = fromDate == null ? ZERO_TIME : fromDate;
            toDate = toDate == null ? ZERO_TIME : toDate;
        }
    }

    record OrgPagesRequest(String status, String search, Instant fromDate, Instant toDate, @Required Pagination.Body pagination) {}

    record OrgIncidentsRequest(String search, Instant fromDate, Instant toDate, @Required Pagination.Body pagination) {}

    record PageRow(@JsonUnwrapped PageResponse page, String projectName) {}

    /** @param aggregates null for a monitor that did not run in the last 30 days */
    record MonitorRow(@JsonUnwrapped SyntheticCheck check, String projectName, CheckResult.Aggregates aggregates) {}

    public static void servers(Ctx c) {
        int organizationId = AuthContext.organizationId(c);
        List<OverviewProject> projects = Db.transaction(tx -> OverviewProject.of(tx, organizationId));
        Map<UUID, Integer> dashboards = Db.transaction(tx -> hostDashboards(tx, organizationId));
        Instant now = Instant.now();
        Partial partial = new Partial();
        List<Servers.Row> servers = projects.stream()
                .flatMap(project -> partial.read("org overview servers: project " + project.id(),
                        "server metrics of project " + project.id(), List.<Servers.Row>of(),
                        () -> Servers.of(project, dashboards.get(project.id()), now)).stream())
                .sorted(Comparator.comparing(Servers.Row::lastReportedAt).reversed()).toList();
        c.json(200, GoJson.h("servers", servers, "refreshedAt", now, "partial", partial.isPartial()));
    }

    /** The host dashboard each project shows. */
    private static Map<UUID, Integer> hostDashboards(Handle tx, int organizationId) {
        DashboardRepository dashboards = DashboardRepository.get();
        Set<Integer> hostDashboards = dashboards.findByOrganization(tx, organizationId).stream()
                .filter(dashboard -> HOST_DASHBOARD.equals(dashboard.templateKey())).map(Dashboard::id).collect(Collectors.toSet());
        return dashboards.findAssignmentsByOrganization(tx, organizationId).stream()
                .filter(assignment -> hostDashboards.contains(assignment.dashboardId()))
                .collect(Collectors.toMap(DashboardAssignment::projectId, DashboardAssignment::dashboardId, (first, next) -> first));
    }

    private static boolean isOrdered(Ctx c, Instant from, Instant to) {
        if (from == null || to == null || !to.isBefore(from)) {
            return true;
        }
        c.json(422, GoJson.error("The end of the range must not be before its start"));
        return false;
    }

    public static void issues(Ctx c) {
        OrgIssuesRequest request = Bodies.bind(c, OrgIssuesRequest.class, INVALID_BODY);
        if (request == null || !isOrdered(c, request.fromDate, request.toDate)) {
            return;
        }
        Page.Request page = new Page.Request(request.pagination.page(), request.pagination.pageSize());
        int maxPages = MAX_ISSUES / page.size();
        if (page.number() > maxPages) {
            c.json(422, GoJson.error("Only the first " + MAX_ISSUES + " issues can be paged; narrow the time range or search"));
            return;
        }
        List<OverviewProject> projects = Db.transaction(tx -> OverviewProject.of(tx, AuthContext.organizationId(c)));
        Partial partial = new Partial();
        Page<Issues.Row> found = new Issues(request.fromDate, request.toDate,
                new ExceptionReads.Search(request.search, request.searchType, false), page, request.orderBy, partial).of(projects);
        Pagination.Info pagination = Pagination.of(page.number(), page.size(), found.total());
        c.json(200, GoJson.h("data", found.rows(), "partial", partial.isPartial(), "pagination", new Pagination.Info(
                page.number(), page.size(), pagination.total(), Math.min(pagination.totalPages(), maxPages))));
    }

    public static void pages(Ctx c) {
        OrgPagesRequest request = Bodies.bind(c, OrgPagesRequest.class, INVALID_BODY);
        if (request == null) {
            return;
        }
        String status = request.status.isEmpty() ? "active" : request.status;
        if (!PAGE_STATUSES.contains(status)) {
            c.json(400, GoJson.error("Invalid status filter"));
            return;
        }
        if (!isOrdered(c, request.fromDate, request.toDate)) {
            return;
        }
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        long page = request.pagination.page();
        int size = request.pagination.pageSize();
        PageRepository pages = PageRepository.get();
        int total = pages.countByOrganization(tx, organizationId, status, request.search, request.fromDate, request.toDate);
        Map<UUID, String> projects = projectNames(OverviewProject.of(tx, organizationId));
        List<PageRow> rows = PageResponse.of(tx, organizationId, pages.findByOrganization(tx, organizationId, status,
                        request.search, request.fromDate, request.toDate, size, request.pagination.offset())).stream()
                .map(view -> new PageRow(view, projects.getOrDefault(view.page().projectId(), ""))).toList();
        c.json(200, GoJson.h("data", rows, "pagination", Pagination.of(page, size, total), "openPagesCount",
                openPages(tx, organizationId)));
    }

    private static int openPages(Handle tx, int organizationId) {
        return PageRepository.get().countByOrganization(tx, organizationId, "open", "", null, null);
    }

    private static Map<UUID, String> projectNames(List<OverviewProject> projects) {
        return projects.stream().collect(Collectors.toMap(OverviewProject::id, OverviewProject::name));
    }

    public static void counts(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        c.json(200, GoJson.h("openPagesCount", openPages(tx, organizationId), "downMonitorsCount",
                SyntheticCheckRepository.get().countDownByOrganization(tx, organizationId)));
    }

    public static void incidents(Ctx c) {
        OrgIncidentsRequest request = Bodies.bind(c, OrgIncidentsRequest.class, INVALID_BODY);
        if (request == null || !isOrdered(c, request.fromDate, request.toDate)) {
            return;
        }
        Handle tx = Db.tx(c);
        long page = request.pagination.page();
        int size = request.pagination.pageSize();
        CheckIncidentRepository incidents = CheckIncidentRepository.get();
        CheckIncidentRepository.Filter filter = new CheckIncidentRepository.Filter(AuthContext.organizationId(c), request.search,
                request.fromDate, request.toDate);
        c.json(200, GoJson.h("data", IncidentViews.ofOrganization(tx, incidents.findByOrganization(tx, filter, size,
                request.pagination.offset())), "pagination", Pagination.of(page, size, incidents.countByOrganization(tx, filter))));
    }

    public static void monitors(Ctx c) {
        int organizationId = AuthContext.organizationId(c);
        Map<UUID, String> projects = projectNames(Db.transaction(tx -> OverviewProject.of(tx, organizationId)));
        List<SyntheticCheck> checks =
                Db.transaction(tx -> SyntheticCheckRepository.get().findByOrganization(tx, organizationId));
        Instant now = Instant.now();
        Partial partial = new Partial();
        Map<Integer, CheckResult.Aggregates> aggregates = new HashMap<>();
        checks.stream().map(SyntheticCheck::projectId).distinct().forEach(project -> aggregates.putAll(
                partial.read("org overview monitors: project " + project, "check results of project " + project, Map.of(),
                        () -> CheckResultRepository.get().aggregatesByProject(project, now.minus(MONITORED), now))));
        List<MonitorRow> rows = checks.stream().map(check -> new MonitorRow(check,
                projects.getOrDefault(check.projectId(), ""), aggregates.get(check.id()))).toList();
        c.json(200, GoJson.h("checks", rows, "partial", partial.isPartial()));
    }
}
