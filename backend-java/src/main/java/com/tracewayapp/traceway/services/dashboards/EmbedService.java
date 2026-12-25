package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.dto.dashboards.EmbedLinkRequest;
import com.tracewayapp.traceway.dto.dashboards.EmbedLinkResponse;
import com.tracewayapp.traceway.dto.dashboards.EmbeddedDashboardResponse;
import com.tracewayapp.traceway.dto.dashboards.WidgetResponse;
import com.tracewayapp.traceway.dto.metrics.MetricQueryRequest;
import com.tracewayapp.traceway.dto.metrics.MetricQueryResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import com.tracewayapp.traceway.security.Jwt;
import com.tracewayapp.traceway.services.metrics.MetricQueries;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/** Share links of dashboards: issued to a member, and read by whoever holds one. */
@Service
public class EmbedService {
    /** A link cannot be revoked on its own, so its lifetime is bounded like a write token's. */
    private static final int MAX_DAYS = 90;
    private static final Duration DEFAULT_LIFETIME = Duration.ofMinutes(5);
    private static final Set<String> THEMES = Set.of("light", "dark");

    private final DashboardRepository dashboardRepository;
    private final Jwt jwt;
    private final MetricQueries metricQueries;

    EmbedService(DashboardRepository dashboardRepository, Jwt jwt, MetricQueries metricQueries) {
        this.dashboardRepository = dashboardRepository;
        this.jwt = jwt;
        this.metricQueries = metricQueries;
    }

    /**
     * Makes a link to a dashboard the project shows.
     *
     * @param theme what the page looks like, empty for what the viewer's system prefers
     * @param timeframes how far back the link looks, when its request names no range
     */
    public EmbedLinkResponse createLink(UUID projectId, int dashboardId, String theme, List<String> timeframes,
            EmbedLinkRequest request) {
        if (!theme.isEmpty() && !THEMES.contains(theme)) {
            throw ApiException.invalid("theme must be light or dark");
        }
        Instant expiresAt = expiry(request);
        EmbedView view = EmbedView.checked(request.from(), request.to(), request.tagFilters(), timeframes);
        if (dashboardRepository.findApplied(projectId, dashboardId).isEmpty()) {
            throw ApiException.notFound("Dashboard is not applied to this project");
        }
        // A link that lives for days shows the last hours before it is opened, not before it was made.
        boolean rolling = request.from() == null && (request.expiresAt() != null || request.expiresInDays() != null);
        EmbedLink link = new EmbedLink(dashboardId, projectId, view, expiresAt, rolling);
        String token = link.token(jwt);
        String page = "/embed/dashboard?dashboard=" + link.dashboardUuid() + (theme.isEmpty() ? "" : "&theme=" + theme);
        return new EmbedLinkResponse(link.dashboardUuid(), page + "#token=" + token, expiresAt, link.secondsLeft(), token);
    }

    /** When the link ends, in whole seconds. */
    private static Instant expiry(EmbedLinkRequest request) {
        Instant now = Instant.now();
        if (request.expiresAt() != null && request.expiresInDays() != null) {
            throw ApiException.invalid("Send expiresAt or expiresInDays, not both");
        }
        if (request.expiresAt() != null) {
            Instant end = request.expiresAt().truncatedTo(ChronoUnit.SECONDS);
            if (!end.isAfter(now) || end.isAfter(now.plus(Duration.ofDays(MAX_DAYS)))) {
                throw ApiException.invalid("expiresAt must be a future RFC 3339 timestamp at most " + MAX_DAYS + " days away");
            }
            return end;
        }
        Long days = request.expiresInDays();
        if (days != null && (days < 1 || days > MAX_DAYS)) {
            throw ApiException.invalid("expiresInDays must be between 1 and " + MAX_DAYS);
        }
        return now.plus(days == null ? DEFAULT_LIFETIME : Duration.ofDays(days)).truncatedTo(ChronoUnit.SECONDS);
    }

    private record Opened(EmbedLink link, Dashboard dashboard) {}

    /** What a link shows, as long as its project still shows the dashboard. */
    private Opened open(String dashboardUuid, String token) {
        EmbedLink link = EmbedLink.verified(jwt, token, dashboardUuid)
                .orElseThrow(() -> new ApiException(401, "Invalid or expired dashboard link"));
        Dashboard dashboard = dashboardRepository.findApplied(link.projectId(), link.dashboardId())
                .orElseThrow(() -> ApiException.notFound("Dashboard is no longer available"));
        return new Opened(link.opened(), dashboard);
    }

    public EmbeddedDashboardResponse dashboard(String dashboardUuid, String token) {
        Opened opened = open(dashboardUuid, token);
        EmbedLink link = opened.link;
        List<WidgetResponse> widgets = EmbedWidgets.shown(Definitions.stored(opened.dashboard).widgets()).stream()
                .map(WidgetResponse::of).toList();
        // Every widget of the open page reads the range its header shows.
        String widgetToken = link.rolling() ? link.pinned().token(jwt) : "";
        return new EmbeddedDashboardResponse(link.expiresAt(), link.secondsLeft(), link.view().from(), opened.dashboard.name(),
                link.view().to(), widgetToken, widgets);
    }

    /** The data of one widget. */
    public MetricQueryResponse widget(String dashboardUuid, String token, String widgetId, BooleanSupplier clientGone) {
        Opened opened = open(dashboardUuid, token);
        Widget widget = WidgetService.find(Definitions.stored(opened.dashboard), widgetId);
        Optional<MetricQueryRequest> query;
        try {
            query = EmbedWidgets.query(widget, opened.link.view());
        } catch (JacksonException e) {
            throw ApiException.invalid("Invalid widget sources");
        }
        return query.map(request -> metricQueries.run(opened.link.projectId(), request, true, clientGone))
                .orElse(MetricQueryResponse.EMPTY);
    }
}
