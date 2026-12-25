package com.tracewayapp.traceway.services.overview;

import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.overview.OverviewIssueResponse;
import com.tracewayapp.traceway.dto.overview.OverviewIssuesRequest;
import com.tracewayapp.traceway.dto.overview.OverviewIssuesResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.IssueGroup;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.TrendPoint;
import com.tracewayapp.traceway.models.telemetry.search.IssueSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionReads;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** The issues of all projects of an organization in one list. */
@Service
public class IssueOverviewService {
    /** Each project has to be read up to the end of the page, so pages do not go on forever. */
    private static final int MAX_ISSUES = 1000;
    private static final Duration TREND = Duration.ofHours(24);
    private static final Set<String> SORTED_BY = Set.of("last_seen", "first_seen", "count");
    private static final String ASCENDING = "_asc";

    private final ProjectRepository projectRepository;
    private final ExceptionReads exceptionReads;

    IssueOverviewService(ProjectRepository projectRepository, ExceptionReads exceptionReads) {
        this.projectRepository = projectRepository;
        this.exceptionReads = exceptionReads;
    }

    /**
     * One page of the issues of every project. Each project contributes as many as the page reaches, in the requested order,
     * so the page is the one a single combined project would have. Must not run in a transaction, which would hold the main
     * database for all of these reads.
     */
    public OverviewIssuesResponse issues(int organizationId, OverviewIssuesRequest request) {
        OverviewRange.requireOrder(request.fromDate(), request.toDate());
        PageRequest page = request.pagination();
        int lastPage = MAX_ISSUES / page.pageSize();
        if (page.page() > lastPage) {
            throw ApiException.invalid("Only the first " + MAX_ISSUES + " issues can be paged; narrow the time range or search");
        }
        String orderBy = SORTED_BY.contains(field(request.orderBy())) ? request.orderBy() : "last_seen";
        Partial partial = new Partial();
        List<OverviewIssueResponse> candidates = new ArrayList<>();
        long total = 0;
        for (OverviewProject project : OverviewProject.of(projectRepository, organizationId)) {
            Page<IssueGroup> found = partial.read("org overview issues: project " + project.id(),
                    "issues of project " + project.id(), new Page<>(List.of(), 0), () -> firstIssues(project, request, orderBy));
            total += found.total();
            if (found.rows() != null) {
                found.rows().forEach(issue -> candidates.add(OverviewIssueResponse.of(issue, project.id(), project.name())));
            }
        }
        List<OverviewIssueResponse> issues = withTrends(candidates.stream().sorted(order(orderBy)).skip(page.offset())
                .limit(page.pageSize()).toList(), partial);
        PageResponse.PageInfo pagination = PageResponse.of(issues, page, total).pagination();
        return new OverviewIssuesResponse(issues, new PageResponse.PageInfo(pagination.page(), pagination.pageSize(), total,
                Math.min(pagination.totalPages(), lastPage)), partial.isPartial());
    }

    private Page<IssueGroup> firstIssues(OverviewProject project, OverviewIssuesRequest request, String orderBy) {
        PageRequest page = request.pagination();
        return exceptionReads.grouped(new Window(project.id(), request.fromDate(), request.toDate()),
                new IssueSearch(request.search(), request.searchType(), false),
                new Page.Request(1, (int) page.page() * page.pageSize()), orderBy);
    }

    private static String field(String orderBy) {
        return orderBy.endsWith(ASCENDING) ? orderBy.substring(0, orderBy.length() - ASCENDING.length()) : orderBy;
    }

    /** Ties go by hash as in the store, so that pages neither repeat nor lose an issue. */
    static Comparator<OverviewIssueResponse> order(String orderBy) {
        Comparator<OverviewIssueResponse> order = switch (field(orderBy)) {
            case "count" -> Comparator.comparingLong(OverviewIssueResponse::count);
            case "first_seen" -> Comparator.comparing(OverviewIssueResponse::firstSeen);
            default -> Comparator.comparing(OverviewIssueResponse::lastSeen);
        };
        return (orderBy.endsWith(ASCENDING) ? order : order.reversed())
                .thenComparing(OverviewIssueResponse::exceptionHash).thenComparing(issue -> issue.projectId().toString());
    }

    private List<OverviewIssueResponse> withTrends(List<OverviewIssueResponse> issues, Partial partial) {
        Instant now = Instant.now();
        Map<UUID, List<String>> hashes = issues.stream().collect(Collectors.groupingBy(OverviewIssueResponse::projectId,
                Collectors.mapping(OverviewIssueResponse::exceptionHash, Collectors.toList())));
        Map<UUID, Map<String, List<TrendPoint>>> trends = new HashMap<>();
        hashes.forEach((project, ofProject) -> trends.put(project, partial.read("org overview issue trends: project " + project,
                "issue trends of project " + project, Map.of(),
                () -> exceptionReads.hourlyTrends(new Window(project, now.minus(TREND), now), ofProject))));
        return issues.stream().map(issue -> issue.withTrend(
                trends.get(issue.projectId()).getOrDefault(issue.exceptionHash(), List.of()))).toList();
    }
}
