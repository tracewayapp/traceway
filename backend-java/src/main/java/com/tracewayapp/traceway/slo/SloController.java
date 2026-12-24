package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleWithChannel;
import com.tracewayapp.traceway.alerting.Cooldowns;
import com.tracewayapp.traceway.alerting.NotificationRuleRepository;
import com.tracewayapp.traceway.alerting.RuleConfigs;
import com.tracewayapp.traceway.alerting.SloAlertSource;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.oncall.Pager;
import com.tracewayapp.traceway.queries.api.ClientWatch;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.telemetry.read.DeadlineExceededException;
import com.tracewayapp.traceway.telemetry.read.SliBucket;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

public final class SloController {
    private static final Duration PREVIEW_WINDOW = Duration.ofHours(24);
    private static final Duration MAX_SERIES_RANGE = Duration.ofDays(91);
    private static final int DEFAULT_INTERVAL = 60;
    private static final int MAX_INTERVAL = 1440;
    private static final int MAX_SERIES_POINTS = 2000;
    private static final Set<Integer> WINDOW_DAYS = Set.of(7, 30, 90);
    private static final String INVALID_BODY = "Invalid request body";

    private SloController() {}

    private record Request(String name, String description, String sliKind, RawJson sliConfig, double targetPercent,
                           int windowDays, int bucketMinutes, Boolean enabled) {

        /** With the texts trimmed; refuses what cannot be saved. */
        Request checked() {
            Request r = new Request(GoStrings.trimSpace(name), GoStrings.trimSpace(description), sliKind, sliConfig,
                    targetPercent, windowDays, bucketMinutes, enabled);
            refuse(r.name.isEmpty(), "Name is required.");
            refuse(GoStrings.utf8Length(r.name) > 200, "Name must be 200 characters or fewer.");
            refuse(GoStrings.utf8Length(r.description) > 2000, "Description must be 2000 characters or fewer.");
            refuse(targetPercent <= 0 || targetPercent >= 100, "Target must be above 0 and below 100 percent.");
            refuse(!WINDOW_DAYS.contains(windowDays), "Window must be 7, 30 or 90 days.");
            return r;
        }

        SliDefinition sli(Handle tx, UUID projectId) {
            return Failed.to("validate SLO", () -> SliDefinition.checked(tx, projectId, sliKind, sliConfig, bucketMinutes));
        }
    }

    private static void refuse(boolean condition, String message) {
        if (condition) {
            throw HttpException.invalid(message);
        }
    }

    private static int id(Ctx c) {
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null || id < 1) {
            throw HttpException.badRequest("Invalid SLO id");
        }
        return id;
    }

    private static Slo find(Ctx c, int id) {
        return Failed.to("load SLO", () -> SloRepository.get().findByIdForProject(Db.tx(c), id, AuthContext.projectId(c)))
                .orElseThrow(() -> HttpException.notFound("SLO not found"));
    }

    /** The alert rules that watch an objective. */
    private static List<NotificationRuleWithChannel> rules(Ctx c, int sloId, String purpose) {
        return Failed.to("load notification rules for " + purpose,
                        () -> NotificationRuleRepository.get().findByProjectWithChannel(Db.tx(c), AuthContext.projectId(c))).stream()
                .filter(rule -> RuleConfigs.sloTarget(rule.ruleType(), rule.config()) == sloId).toList();
    }

    public static void list(Ctx c) {
        c.json(200, GoJson.h("slos", Failed.to("list SLOs",
                () -> SloRepository.get().findByProject(Db.tx(c), AuthContext.projectId(c)))));
    }

    public static void create(Ctx c) {
        Request body = Bodies.bind(c, Request.class, INVALID_BODY);
        if (body == null) {
            return;
        }
        Handle tx = Db.tx(c);
        UUID projectId = AuthContext.projectId(c);
        Request r = body.checked();
        int userId = AuthContext.userId(c);
        Slo draft = Slo.created(projectId, r.name, r.description, r.sli(tx, projectId), r.targetPercent, r.windowDays,
                r.enabled == null || r.enabled, userId > 0 ? userId : null);
        Slo slo = draft.withId(Failed.to("create SLO", () -> SloRepository.get().create(tx, draft)));
        Db.onCommit(c, Slos::wake);
        c.json(201, slo);
    }

    public static void get(Ctx c) {
        Slo slo = find(c, id(c));
        c.json(200, GoJson.h("slo", slo, "rules", rules(c, slo.id(), "SLO")));
    }

    public static void update(Ctx c) {
        int id = id(c);
        Request body = Bodies.bind(c, Request.class, INVALID_BODY);
        if (body == null) {
            return;
        }
        Slo before = find(c, id);
        Handle tx = Db.tx(c);
        Request r = body.checked();
        SliDefinition sli = r.sli(tx, before.projectId());
        Slo edited = before.edited(r.name, r.description, sli, r.targetPercent, r.windowDays,
                r.enabled == null ? before.enabled() : r.enabled);
        Failed.to("update SLO", () -> SloRepository.get().update(tx, edited));
        if (!before.sliKind().equals(sli.kind()) || !sli.sameAs(before)) {
            Failed.to("reset SLO history", () -> SloRepository.get().resetHistory(tx, id, edited.updatedAt()));
        }
        Db.onCommit(c, Slos::wake);
        c.json(200, Failed.to("reload SLO",
                () -> SloRepository.get().findByIdForProject(tx, id, before.projectId()).orElseThrow()));
    }

    public static void delete(Ctx c) {
        Slo slo = find(c, id(c));
        Handle tx = Db.tx(c);
        for (NotificationRuleWithChannel rule : rules(c, slo.id(), "SLO cleanup")) {
            Failed.to("resolve pages for deleted SLO",
                    () -> Pager.resolveRulePage(tx, rule.id(), SloAlertSource.dedupToken(slo.id())));
            Failed.to("delete rule of deleted SLO", () -> NotificationRuleRepository.get().delete(tx, rule.id()));
            Cooldowns.clearRule(rule.id());
        }
        Failed.to("delete SLO", () -> SloRepository.get().delete(tx, slo.id(), slo.projectId()));
        Db.onCommit(c, () -> {
            try {
                SloBucketRepository.get().deleteBySlo(slo.projectId(), slo.id());
            } catch (RuntimeException e) {
                Log.error("failed to delete buckets of deleted SLO " + slo.id(), e);
            }
        });
        c.json(200, GoJson.h("deleted", true));
    }

    private record SeriesRequest(String fromDate, String toDate, int intervalMinutes) {}

    public static void series(Ctx c) {
        int id = id(c);
        SeriesRequest r = Bodies.bind(c, SeriesRequest.class, INVALID_BODY);
        if (r == null) {
            return;
        }
        Instant now = Instant.now();
        Instant from = date(r.fromDate, "fromDate", now.minus(Duration.ofHours(24)));
        Instant to = date(r.toDate, "toDate", now);
        refuse(!to.isAfter(from), "toDate must be after fromDate.");
        Instant start = Computation.later(from, to.minus(MAX_SERIES_RANGE));
        int wanted = r.intervalMinutes < 1 ? DEFAULT_INTERVAL : Math.min(r.intervalMinutes, MAX_INTERVAL);
        double minutes = Duration.between(start, to).toNanos() / 60e9;
        int interval = Math.max(wanted, (int) ((minutes + MAX_SERIES_POINTS - 1) / MAX_SERIES_POINTS));
        c.json(200, GoJson.h("buckets", Failed.to("load SLO series",
                () -> SloBucketRepository.get().series(AuthContext.projectId(c), id, start, to, interval))));
    }

    private static Instant date(String value, String name, Instant fallback) {
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            return GoJson.parseTime(value).toInstant();
        } catch (IllegalArgumentException e) {
            throw HttpException.badRequest("Invalid " + name);
        }
    }

    private record PreviewRequest(String sliKind, RawJson sliConfig, int bucketMinutes) {}

    public static void preview(Ctx c) throws IOException {
        PreviewRequest r = Bodies.bind(c, PreviewRequest.class, INVALID_BODY);
        if (r == null) {
            return;
        }
        UUID projectId = AuthContext.projectId(c);
        SliDefinition sli = Failed.to("validate the SLO preview",
                () -> SliDefinition.checked(null, projectId, r.sliKind, r.sliConfig, r.bucketMinutes));
        Instant to = Computation.floor(Instant.now(), Duration.ofMinutes(sli.bucketMinutes()));
        Instant from = to.minus(PREVIEW_WINDOW);
        Events events;
        try {
            events = ClientWatch.reads(c, Interruption.untilCanceled(), () -> slices(Slo.draft(projectId, sli, to), from, to)).stream()
                    .map(slice -> new Events(slice.good(), slice.total())).reduce(new Events(0, 0), Events::plus);
        } catch (SliQuery.ProblemException e) {
            throw HttpException.invalid(e.getMessage());
        } catch (DeadlineExceededException e) {
            throw new HttpException(504, "SLO preview timed out.");
        } catch (RuntimeException e) {
            throw Failed.at("failed to preview SLO", e);
        }
        Double share = events.sli();
        Map<String, Object> response = GoJson.h("good", events.good(), "total", events.total(), "sli",
                share == null ? null : (Double) (share * 100), "from", from, "to", to);
        c.json(200, response);
    }

    private static List<SliBucket> slices(Slo slo, Instant from, Instant to) {
        try {
            return SliceReader.read(slo, from, to);
        } catch (IOException e) {
            throw new UncheckedIOException(e.getMessage(), e);
        }
    }

    public static void breachedCount(Ctx c) {
        c.json(200, GoJson.h("count", Failed.to("count breached SLOs",
                () -> SloRepository.get().countBreachedByProject(Db.tx(c), AuthContext.projectId(c)))));
    }
}
