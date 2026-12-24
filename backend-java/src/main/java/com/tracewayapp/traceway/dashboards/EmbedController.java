package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.auth.Jwt;
import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.Definition;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.metrics.MetricQueries;
import com.tracewayapp.traceway.metrics.MetricQueryRequest;
import com.tracewayapp.traceway.util.GoFormat;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Share links: issued to a member, and read by whoever holds one. */
@Singleton
final class EmbedController {
    private static final String BEARER = "Bearer ";

    private final DashboardRepository dashboardRepository;
    private final Jwt jwt;
    private final Db db;
    private final MetricQueries metricQueries;

    @Inject
    EmbedController(DashboardRepository dashboardRepository, Jwt jwt, Db db, MetricQueries metricQueries) {
        this.dashboardRepository = dashboardRepository;
        this.jwt = jwt;
        this.db = db;
        this.metricQueries = metricQueries;
    }

    record CreatedLink(UUID dashboardUuid, String embedPath, Instant expiresAt, long expiresInSeconds, String token) {}

    private record Opened(EmbedLink link, Dashboard dashboard, Definition definition) {}

    void createToken(Ctx c) {
        c.header("Cache-Control", "no-store");
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            throw HttpException.badRequest("Invalid dashboard id");
        }
        String theme = c.query("theme");
        if (!List.of("", "light", "dark").contains(theme)) {
            throw HttpException.invalid("theme must be light or dark");
        }
        EmbedOptions options = EmbedOptions.read(c);
        if (options == null) {
            return;
        }
        Instant expiresAt = options.expiry();
        EmbedView view = options.view(c.queryArray("timeframe"));
        UUID projectId = AuthContext.projectId(c);
        Failed.to("load dashboard " + id + " for embedding", () -> dashboardRepository.findApplied(Db.tx(c), projectId, id))
                .orElseThrow(() -> HttpException.notFound("Dashboard is not applied to this project"));
        EmbedLink link = new EmbedLink(id, projectId, view, expiresAt, options.rolling());
        String token = link.token(jwt);
        c.json(201, new CreatedLink(link.dashboardUuid(), "/embed/dashboard?dashboard=" + link.dashboardUuid()
                + (theme.isEmpty() ? "" : "&theme=" + theme) + "#token=" + token, expiresAt, link.secondsLeft(), token));
    }

    private Opened open(Ctx c) {
        c.header("Cache-Control", "no-store");
        String authorization = c.header("Authorization");
        EmbedLink link = authorization.startsWith(BEARER)
                ? EmbedLink.verified(jwt, authorization.substring(BEARER.length()), c.param("uuid")) : null;
        if (link == null) {
            throw new HttpException(401, "Invalid or expired dashboard link");
        }
        Dashboard dashboard = Failed.to("load embedded dashboard " + link.dashboardId(), () -> db.transaction(tx ->
                dashboardRepository.findApplied(tx, link.projectId(), link.dashboardId()).orElse(null)));
        if (dashboard == null) {
            throw HttpException.notFound("Dashboard is no longer available");
        }
        return new Opened(link.rolling() ? link.withView(link.view().rolledForward(), true) : link, dashboard,
                Definitions.stored(dashboard));
    }

    void dashboard(Ctx c) {
        Opened opened = open(c);
        EmbedLink link = opened.link;
        Map<String, Object> response = GoJson.h("name", opened.dashboard.name(),
                "widgets", EmbedWidgets.shown(opened.definition.widgets()), "from", link.view().from(), "to", link.view().to(),
                "expiresAt", link.expiresAt(), "expiresInSeconds", link.secondsLeft());
        if (link.rolling()) {
            // Pins every widget of the open page to the range its header shows.
            response.put("widgetToken", link.withView(link.view(), false).token(jwt));
        }
        c.json(200, response);
    }

    void widget(Ctx c) {
        Opened opened = open(c);
        int index = opened.definition.find(c.param("wid"));
        if (index < 0) {
            throw HttpException.notFound("Widget not found");
        }
        Widget widget = opened.definition.widgets().get(index);
        MetricQueryRequest query;
        try {
            query = EmbedWidgets.query(widget, opened.link.view());
        } catch (IOException e) {
            throw HttpException.invalid("Invalid widget sources");
        }
        c.json(200, query == null ? new MetricQueries.Response(List.of(), 0)
                : metricQueries.run(c, opened.link.projectId(), query, true));
    }
}
