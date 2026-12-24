package com.tracewayapp.traceway.monitors.api;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.alerting.NotificationRuleRepository;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.auth.BearerIdentity;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.monitors.CheckLimit;
import com.tracewayapp.traceway.monitors.engine.Synthetics;
import com.tracewayapp.traceway.monitors.engine.SyntheticsSettings.BrowserMode;
import com.tracewayapp.traceway.monitors.engine.SyntheticsSettings;
import com.tracewayapp.traceway.monitors.model.CheckResult;
import com.tracewayapp.traceway.monitors.model.CheckRun;
import com.tracewayapp.traceway.monitors.model.CheckStatus;
import com.tracewayapp.traceway.monitors.model.CheckType;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.monitors.store.CheckIncidentRepository;
import com.tracewayapp.traceway.monitors.store.CheckResultRepository;
import com.tracewayapp.traceway.monitors.store.CheckRunRepository;
import com.tracewayapp.traceway.monitors.store.SyntheticCheckRepository;
import com.tracewayapp.traceway.oncall.Pager;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectHooks;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.Pagination;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Monitors: their settings, their results and the files failed browser runs leave. */
@Singleton
public final class SyntheticCheckController {
    private static final String BROWSER_MODE_OFF = "This instance is not running in a mode that can execute browser checks. "
            + "An operator needs to enable SYNTHETICS_BROWSER_MODE=embedded (the :browser image) or connect a runner fleet with "
            + "SYNTHETICS_BROWSER_MODE=remote. See https://docs.tracewayapp.com/server/runner";
    private static final String BROWSER_PROBE_WRITE = "Browser probes run Playwright code on a runner. A person must write the "
            + "test by hand, test it manually and review it before saving the probe in the dashboard.";
    private static final Set<String> RESULT_FILTERS = Set.of("", CheckStatus.UP, CheckStatus.DOWN, CheckStatus.MISSED);
    private static final int RECENT_INCIDENTS = 20;

    private final SyntheticCheckRepository syntheticCheckRepository;
    private final CheckResultRepository checkResultRepository;
    private final ProjectRepository projectRepository;
    private final CheckLimit checkLimit;
    private final IncidentViews incidentViews;
    private final CheckIncidentRepository checkIncidentRepository;
    private final CheckRunRepository checkRunRepository;
    private final NotificationRuleRepository notificationRuleRepository;
    private final ObjectStore objectStore;
    private final Pager pager;
    private final Synthetics synthetics;
    private final CheckValidation validation;

    @Inject
    public SyntheticCheckController(SyntheticCheckRepository syntheticCheckRepository,
            CheckResultRepository checkResultRepository, ProjectRepository projectRepository, CheckLimit checkLimit,
            IncidentViews incidentViews, CheckIncidentRepository checkIncidentRepository, CheckRunRepository checkRunRepository,
            NotificationRuleRepository notificationRuleRepository, ObjectStore objectStore, Pager pager, Synthetics synthetics) {
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.checkResultRepository = checkResultRepository;
        this.projectRepository = projectRepository;
        this.checkLimit = checkLimit;
        this.incidentViews = incidentViews;
        this.checkIncidentRepository = checkIncidentRepository;
        this.checkRunRepository = checkRunRepository;
        this.notificationRuleRepository = notificationRuleRepository;
        this.objectStore = objectStore;
        this.pager = pager;
        this.synthetics = synthetics;
        this.validation = new CheckValidation(synthetics.settings().allowPrivateTargets());
    }

    record CheckRequest(String name, String checkType, Boolean enabled, int intervalSeconds, int timeoutSeconds,
                        int failureThreshold, RawJson config) {
        CheckRequest {
            name = name.strip();
        }
    }

    record RangeRequest(String fromDate, String toDate) {}

    record ResultsRequest(String fromDate, String toDate, String status, Pagination.Body pagination) {
        ResultsRequest {
            // An absent object is one with zeros, which the limits then refuse.
            pagination = pagination == null ? new Pagination.Body(0, 0) : pagination;
        }
    }

    record SeriesRequest(String fromDate, String toDate, int intervalMinutes) {}

    record CheckOverview(@JsonUnwrapped SyntheticCheck check, CheckResult.Aggregates aggregates) {}

    // ---- settings --------------------------------------------------------------------------------------------

    public void list(Ctx c) {
        c.json(200, Map.of("checks", syntheticCheckRepository.findByProject(Db.tx(c), AuthContext.projectId(c))));
    }

    public void overview(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        RangeRequest request = Requests.body(c, RangeRequest.class);
        Requests.Range range = Requests.Range.of(request.fromDate(), request.toDate());
        List<SyntheticCheck> checks = syntheticCheckRepository.findByProject(Db.tx(c), projectId);
        Map<Integer, CheckResult.Aggregates> aggregates =
                checkResultRepository.aggregatesByProject(projectId, range.from(), range.to());
        c.json(200, Map.of("checks", checks.stream().map(check -> new CheckOverview(check, aggregates.get(check.id()))).toList()));
    }

    public void create(Ctx c) throws Exception {
        UUID projectId = AuthContext.projectId(c);
        CheckRequest request = Requests.body(c, CheckRequest.class);
        String type = request.checkType();
        refuseAgentScript(c, type);
        validation.validate(request, type, request.config(), null);
        // Only here: an existing browser check stays editable after the operator turned the mode off.
        refuseWithoutBrowserMode(type);

        Handle tx = Db.tx(c);
        checkLimit(tx, projectId);
        Instant now = Instant.now();
        SyntheticCheck check = new SyntheticCheck(0, projectId, request.name(), type, !Boolean.FALSE.equals(request.enabled()),
                request.intervalSeconds(), request.timeoutSeconds(), request.config(), request.failureThreshold(),
                CheckStatus.UNKNOWN, 0, null, null, now, now, now);
        c.json(201, check.withId(syntheticCheckRepository.create(tx, check)));
    }

    private void checkLimit(Handle tx, UUID projectId) throws Exception {
        Integer organizationId = projectRepository.findById(tx, projectId).map(Project::organizationId).orElse(null);
        if (organizationId == null) {
            return;
        }
        try {
            checkLimit.check(tx, organizationId);
        } catch (ProjectHooks.LimitExceededException e) {
            throw HttpException.invalid(e.getMessage());
        }
    }

    /** A script runs with whatever the runner can reach, so only a person in the dashboard may save one. */
    private static void refuseAgentScript(Ctx c, String type) {
        BearerIdentity identity = AuthContext.identity(c);
        if (type.equals(CheckType.BROWSER) && (identity == null || identity.isAgent())) {
            throw HttpException.forbidden(BROWSER_PROBE_WRITE);
        }
    }

    private void refuseWithoutBrowserMode(String type) {
        if (type.equals(CheckType.BROWSER) && synthetics.settings().browserMode() == BrowserMode.OFF) {
            throw HttpException.invalid(BROWSER_MODE_OFF);
        }
    }

    public void get(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        int id = checkId(c);
        Handle tx = Db.tx(c);
        SyntheticCheck check = find(tx, id, projectId);
        c.json(200, Map.of("check", check,
                "incidents", incidentViews.ofCheck(tx, checkIncidentRepository.findRecentByCheck(tx, id, RECENT_INCIDENTS))));
    }

    public void update(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        int id = checkId(c);
        CheckRequest request = Requests.body(c, CheckRequest.class);
        Handle tx = Db.tx(c);
        SyntheticCheck saved = syntheticCheckRepository.findByIdForUpdate(tx, id)
                .filter(check -> check.projectId().equals(projectId)).orElseThrow(SyntheticCheckController::notFound);
        // The type is fixed: configuration, queued runs and the history all depend on it.
        if (request.config() != null) {
            refuseAgentScript(c, saved.checkType());
        }
        RawJson config = request.config() == null ? saved.config() : request.config();
        validation.validate(request, saved.checkType(), config, saved);

        boolean enabled = request.enabled() == null ? saved.enabled() : request.enabled();
        Instant now = Instant.now();
        // Due at once, so that a new configuration does not wait for the old interval to pass.
        SyntheticCheck check = new SyntheticCheck(id, projectId, request.name(), saved.checkType(), enabled, request.intervalSeconds(),
                request.timeoutSeconds(), config, request.failureThreshold(), saved.currentStatus(), saved.consecutiveFailures(),
                saved.lastRunAt(), saved.lastStateChangeAt(), now, saved.createdAt(), now);
        syntheticCheckRepository.update(tx, check);
        if (saved.enabled() && !enabled) {
            checkRunRepository.pauseCheck(tx, id);
        }
        c.json(200, check);
    }

    public void delete(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        int id = checkId(c);
        Handle tx = Db.tx(c);
        find(tx, id, projectId);
        // Runs and incidents go with the check, but a page one of its alerts opened would stay open forever.
        notificationRuleRepository.findByProjectWithChannel(tx, projectId).stream()
                .filter(rule -> rule.ruleType().equals("check_down"))
                .forEach(rule -> pager.resolveRulePage(tx, rule.id(), "check:" + id));
        syntheticCheckRepository.delete(tx, id, projectId);
        c.json(200, Map.of("deleted", true));
    }

    public void runNow(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        int id = checkId(c);
        Handle tx = Db.tx(c);
        SyntheticCheck check = find(tx, id, projectId);
        // Nobody would claim the run, and it would end as a missed result.
        refuseWithoutBrowserMode(check.checkType());
        if (checkRunRepository.hasPendingForCheck(tx, id)) {
            throw HttpException.invalid("A run for this check is already queued.");
        }
        Instant now = Instant.now();
        checkRunRepository.enqueue(tx,
                CheckRun.queued(check, now, SyntheticsSettings.runExpiry(now, check.intervalSeconds()), now));
        Db.onCommit(c, synthetics::wake);
        c.json(200, Map.of("queued", true));
    }

    public void openCount(Ctx c) {
        c.json(200, Map.of("count", syntheticCheckRepository.countDownByProject(Db.tx(c), AuthContext.projectId(c))));
    }

    // ---- results ---------------------------------------------------------------------------------------------

    public void results(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        int id = checkId(c);
        ResultsRequest request = Requests.body(c, ResultsRequest.class);
        Requests.Range range = Requests.Range.of(request.fromDate(), request.toDate());
        if (!RESULT_FILTERS.contains(request.status())) {
            throw HttpException.badRequest("Invalid status filter");
        }
        long page = request.pagination().page();
        int pageSize = request.pagination().pageSize();
        CheckResultRepository.Page found = checkResultRepository
                .findByCheck(projectId, id, range.from(), range.to(), request.status(), Math.clamp(page, 1, Integer.MAX_VALUE), pageSize);
        c.json(200, new Pagination.Response<>(found.entries(), Pagination.of(page, pageSize, found.total())));
    }

    public void series(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        int id = checkId(c);
        SeriesRequest request = Requests.body(c, SeriesRequest.class);
        Requests.Range range = Requests.Range.of(request.fromDate(), request.toDate());
        int interval = request.intervalMinutes() < 1 ? 5 : Math.min(request.intervalMinutes(), 1440);
        c.json(200, Map.of("series", checkResultRepository.seriesByCheck(projectId, id, range.from(), range.to(), interval)));
    }

    public void screenshot(Ctx c) {
        c.data(200, "image/png", file(c, "", "Invalid screenshot key", "Screenshot not found"));
    }

    public void output(Ctx c) {
        c.data(200, "text/plain; charset=utf-8", file(c, ".log", "Invalid output key", "Output not found"));
    }

    /** A stored file of a failed run. The key has to lie under the caller's own project. */
    private byte[] file(Ctx c, String suffix, String invalid, String missing) {
        String key = c.query("key");
        if (!key.startsWith("synthetics/" + AuthContext.projectId(c) + "/") || key.contains("..") || !key.endsWith(suffix)) {
            throw HttpException.badRequest(invalid);
        }
        try {
            return objectStore.read(key);
        } catch (IOException e) {
            throw HttpException.notFound(missing);
        }
    }

    // ---- shared ----------------------------------------------------------------------------------------------

    private static int checkId(Ctx c) {
        return Requests.id(c, "id", "Invalid check id");
    }

    private SyntheticCheck find(Handle tx, int id, UUID projectId) {
        return syntheticCheckRepository.findByIdForProject(tx, id, projectId).orElseThrow(SyntheticCheckController::notFound);
    }

    private static HttpException notFound() {
        return HttpException.notFound("Check not found");
    }
}
