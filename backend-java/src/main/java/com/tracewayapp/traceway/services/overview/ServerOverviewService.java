package com.tracewayapp.traceway.services.overview;

import com.tracewayapp.traceway.dto.overview.OrganizationServersResponse;
import com.tracewayapp.traceway.dto.overview.ServerResponse;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.DashboardAssignment;
import com.tracewayapp.traceway.repositories.telemetry.MetricReads;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** The servers of all projects of an organization. */
@Service
public class ServerOverviewService {
    private static final String HOST_DASHBOARD = "traceway-otel-agent";

    private final ProjectRepository projectRepository;
    private final DashboardRepository dashboardRepository;
    private final MetricReads metricReads;

    ServerOverviewService(ProjectRepository projectRepository, DashboardRepository dashboardRepository, MetricReads metricReads) {
        this.projectRepository = projectRepository;
        this.dashboardRepository = dashboardRepository;
        this.metricReads = metricReads;
    }

    /** Must not run in a transaction, which would hold the main database while the metrics of every project are read. */
    public OrganizationServersResponse servers(int organizationId) {
        List<OverviewProject> projects = OverviewProject.of(projectRepository, organizationId);
        Map<UUID, Integer> dashboards = hostDashboards(organizationId);
        Instant now = Instant.now();
        Partial partial = new Partial();
        List<ServerResponse> servers = new ArrayList<>();
        for (OverviewProject project : projects) {
            servers.addAll(partial.read("org overview servers: project " + project.id(),
                    "server metrics of project " + project.id(), List.of(),
                    () -> Servers.of(metricReads, project, dashboards.get(project.id()), now)));
        }
        servers.sort(Comparator.comparing(ServerResponse::lastReportedAt).reversed());
        return new OrganizationServersResponse(partial.isPartial(), now, servers);
    }

    /** The host dashboard each project shows. */
    private Map<UUID, Integer> hostDashboards(int organizationId) {
        Set<Integer> hostDashboards = dashboardRepository.findByOrganization(organizationId).stream()
                .filter(dashboard -> HOST_DASHBOARD.equals(dashboard.templateKey())).map(Dashboard::id)
                .collect(Collectors.toSet());
        return dashboardRepository.findAssignmentsByOrganization(organizationId).stream()
                .filter(assignment -> hostDashboards.contains(assignment.dashboardId()))
                .collect(Collectors.toMap(DashboardAssignment::projectId, DashboardAssignment::dashboardId, (first, _) -> first));
    }
}
