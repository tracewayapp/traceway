package com.tracewayapp.traceway.services.overview;

import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.oncall.OncallPageResponse;
import com.tracewayapp.traceway.dto.overview.OverviewCountsResponse;
import com.tracewayapp.traceway.dto.overview.OverviewIncidentsRequest;
import com.tracewayapp.traceway.dto.overview.OverviewMonitorsResponse;
import com.tracewayapp.traceway.dto.overview.OverviewPageResponse;
import com.tracewayapp.traceway.dto.overview.OverviewPagesRequest;
import com.tracewayapp.traceway.dto.overview.OverviewPagesResponse;
import com.tracewayapp.traceway.dto.synthetics.CheckResponse;
import com.tracewayapp.traceway.dto.synthetics.OrganizationIncidentResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.OrganizationMember;
import com.tracewayapp.traceway.models.oncall.Page;
import com.tracewayapp.traceway.models.synthetics.CheckResult;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.repositories.telemetry.CheckResultRepository;
import com.tracewayapp.traceway.repositories.transactional.CheckIncidentRepository;
import com.tracewayapp.traceway.repositories.transactional.PageRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import com.tracewayapp.traceway.services.oncall.OncallService;
import com.tracewayapp.traceway.services.synthetics.IncidentViews;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** The on-call pages, incidents and monitors of all projects of an organization. */
@Service
public class OrganizationOverviewService {
    private static final Duration MONITORED = Duration.ofDays(30);
    private static final String ACTIVE = "active";
    private static final Set<String> PAGE_STATUSES = Set.of(ACTIVE, Page.OPEN, Page.ACKNOWLEDGED, Page.RESOLVED);

    private final ProjectRepository projectRepository;
    private final PageRepository pageRepository;
    private final OncallService oncallService;
    private final SyntheticCheckRepository syntheticCheckRepository;
    private final CheckResultRepository checkResultRepository;
    private final CheckIncidentRepository checkIncidentRepository;
    private final IncidentViews incidentViews;

    OrganizationOverviewService(ProjectRepository projectRepository, PageRepository pageRepository, OncallService oncallService,
            SyntheticCheckRepository syntheticCheckRepository, CheckResultRepository checkResultRepository,
            CheckIncidentRepository checkIncidentRepository, IncidentViews incidentViews) {
        this.projectRepository = projectRepository;
        this.pageRepository = pageRepository;
        this.oncallService = oncallService;
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.checkResultRepository = checkResultRepository;
        this.checkIncidentRepository = checkIncidentRepository;
        this.incidentViews = incidentViews;
    }

    public OverviewPagesResponse pages(int organizationId, OverviewPagesRequest request) {
        String status = request.status().isEmpty() ? ACTIVE : request.status();
        if (!PAGE_STATUSES.contains(status)) {
            throw ApiException.badRequest("Invalid status filter");
        }
        OverviewRange.requireOrder(request.fromDate(), request.toDate());
        PageRequest page = request.pagination();
        int total = pageRepository.countByOrganization(organizationId, status, request.search(), request.fromDate(),
                request.toDate());
        List<Page> found = pageRepository.findByOrganization(organizationId, status, request.search(), request.fromDate(),
                request.toDate(), page.pageSize(), page.offset());
        List<OverviewPageResponse> pages = withNames(organizationId, found);
        return new OverviewPagesResponse(pages, countOpenPages(organizationId), PageResponse.of(pages, page, total).pagination());
    }

    private List<OverviewPageResponse> withNames(int organizationId, List<Page> pages) {
        Map<UUID, String> projects = projectNames(organizationId);
        boolean handled = pages.stream().anyMatch(page -> page.acknowledgedBy() != null || page.resolvedBy() != null);
        Map<Integer, OrganizationMember> members = handled ? oncallService.members(organizationId) : Map.of();
        return pages.stream().map(page -> new OverviewPageResponse(OncallPageResponse.of(page, members),
                projects.getOrDefault(page.projectId(), ""))).toList();
    }

    private Map<UUID, String> projectNames(int organizationId) {
        return OverviewProject.of(projectRepository, organizationId).stream()
                .collect(Collectors.toMap(OverviewProject::id, OverviewProject::name));
    }

    private int countOpenPages(int organizationId) {
        return pageRepository.countByOrganization(organizationId, Page.OPEN, "", null, null);
    }

    public OverviewCountsResponse counts(int organizationId) {
        return new OverviewCountsResponse(syntheticCheckRepository.countDownByOrganization(organizationId),
                countOpenPages(organizationId));
    }

    public PageResponse<OrganizationIncidentResponse> incidents(int organizationId, OverviewIncidentsRequest request) {
        OverviewRange.requireOrder(request.fromDate(), request.toDate());
        PageRequest page = request.pagination();
        CheckIncidentRepository.Filter filter = new CheckIncidentRepository.Filter(organizationId, request.search(),
                request.fromDate(), request.toDate());
        return PageResponse.of(incidentViews.ofOrganization(
                        checkIncidentRepository.findByOrganization(filter, page.pageSize(), page.offset())),
                page, checkIncidentRepository.countByOrganization(filter));
    }

    /** Must not run in a transaction, which would hold the main database while the results of every project are read. */
    public OverviewMonitorsResponse monitors(int organizationId) {
        Map<UUID, String> projects = projectNames(organizationId);
        List<SyntheticCheck> checks = syntheticCheckRepository.findByOrganization(organizationId);
        Instant now = Instant.now();
        Partial partial = new Partial();
        Map<Integer, CheckResult.Aggregates> aggregates = new HashMap<>();
        checks.stream().map(SyntheticCheck::projectId).distinct().forEach(project -> aggregates.putAll(
                partial.read("org overview monitors: project " + project, "check results of project " + project, Map.of(),
                        () -> checkResultRepository.aggregatesByProject(project, now.minus(MONITORED), now))));
        return new OverviewMonitorsResponse(checks.stream().map(check -> new OverviewMonitorsResponse.Row(CheckResponse.of(check),
                projects.getOrDefault(check.projectId(), ""), aggregates.get(check.id()))).toList(), partial.isPartial());
    }
}
