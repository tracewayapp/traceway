package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.config.SyntheticsSettings;
import com.tracewayapp.traceway.config.SyntheticsSettings.BrowserMode;
import com.tracewayapp.traceway.db.AfterCommit;
import com.tracewayapp.traceway.dto.synthetics.CheckIncidentResponse;
import com.tracewayapp.traceway.dto.synthetics.CheckRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.notifications.RuleType;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.synthetics.CheckRun;
import com.tracewayapp.traceway.models.synthetics.CheckStatus;
import com.tracewayapp.traceway.models.synthetics.CheckType;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.repositories.transactional.CheckIncidentRepository;
import com.tracewayapp.traceway.repositories.transactional.CheckRunRepository;
import com.tracewayapp.traceway.repositories.transactional.NotificationRuleRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import com.tracewayapp.traceway.services.accounts.PlanLimits;
import com.tracewayapp.traceway.services.oncall.Pager;
import com.tracewayapp.traceway.validation.RequestValidator;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** What members do with the monitors of a project; {@link Synthetics} runs them. */
@Service
public class SyntheticCheckService {
    private static final String BROWSER_MODE_OFF = "This instance is not running in a mode that can execute browser checks. "
            + "An operator needs to enable SYNTHETICS_BROWSER_MODE=embedded (the :browser image) or connect a runner fleet with "
            + "SYNTHETICS_BROWSER_MODE=remote. See https://docs.tracewayapp.com/server/runner";
    private static final String BROWSER_PROBE_WRITE = "Browser probes run Playwright code on a runner. A person must write the "
            + "test by hand, test it manually and review it before saving the probe in the dashboard.";
    private static final int RECENT_INCIDENTS = 20;

    private final SyntheticCheckRepository syntheticCheckRepository;
    private final CheckRunRepository checkRunRepository;
    private final CheckIncidentRepository checkIncidentRepository;
    private final NotificationRuleRepository notificationRuleRepository;
    private final ProjectRepository projectRepository;
    private final IncidentViews incidentViews;
    private final CheckConfigValidator checkConfigValidator;
    private final RequestValidator requestValidator;
    private final PlanLimits planLimits;
    private final Pager pager;
    private final Synthetics synthetics;
    private final SyntheticsSettings settings;

    SyntheticCheckService(SyntheticCheckRepository syntheticCheckRepository, CheckRunRepository checkRunRepository,
            CheckIncidentRepository checkIncidentRepository, NotificationRuleRepository notificationRuleRepository,
            ProjectRepository projectRepository, IncidentViews incidentViews, CheckConfigValidator checkConfigValidator,
            RequestValidator requestValidator, PlanLimits planLimits, Pager pager, Synthetics synthetics,
            SyntheticsSettings settings) {
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.checkRunRepository = checkRunRepository;
        this.checkIncidentRepository = checkIncidentRepository;
        this.notificationRuleRepository = notificationRuleRepository;
        this.projectRepository = projectRepository;
        this.incidentViews = incidentViews;
        this.checkConfigValidator = checkConfigValidator;
        this.requestValidator = requestValidator;
        this.planLimits = planLimits;
        this.pager = pager;
        this.synthetics = synthetics;
        this.settings = settings;
    }

    public List<SyntheticCheck> list(UUID projectId) {
        return syntheticCheckRepository.findByProject(projectId);
    }

    public SyntheticCheck get(UUID projectId, int id) {
        return found(syntheticCheckRepository.findByIdForProject(id, projectId));
    }

    private static SyntheticCheck found(Optional<SyntheticCheck> check) {
        return check.orElseThrow(() -> ApiException.notFound("Check not found"));
    }

    public List<CheckIncidentResponse> recentIncidents(int id) {
        return incidentViews.ofCheck(checkIncidentRepository.findRecentByCheck(id, RECENT_INCIDENTS));
    }

    public int countDown(UUID projectId) {
        return syntheticCheckRepository.countDownByProject(projectId);
    }

    /** @param agent whether the caller is an agent and not a person in the dashboard */
    @Transactional
    public SyntheticCheck create(UUID projectId, boolean agent, CheckRequest request) {
        String type = request.checkType();
        refuseAgentScript(agent, type);
        requestValidator.check(request);
        checkConfigValidator.check(request, null);
        // Only here: an existing browser check stays editable after the operator turned the mode off.
        refuseWithoutBrowserMode(type);
        projectRepository.findById(projectId).map(Project::organizationId).ifPresent(planLimits::checkMonitors);
        Instant now = Instant.now();
        SyntheticCheck check = new SyntheticCheck(0, projectId, request.name(), type, !Boolean.FALSE.equals(request.enabled()),
                request.intervalSeconds(), request.timeoutSeconds(), request.config(), request.failureThreshold(),
                CheckStatus.UNKNOWN, 0, null, null, now, now, now);
        return check.withId(syntheticCheckRepository.create(check));
    }

    /** A script runs with whatever the runner can reach, so only a person in the dashboard may save one. */
    private static void refuseAgentScript(boolean agent, String type) {
        if (agent && type.equals(CheckType.BROWSER)) {
            throw ApiException.forbidden(BROWSER_PROBE_WRITE);
        }
    }

    private void refuseWithoutBrowserMode(String type) {
        if (type.equals(CheckType.BROWSER) && settings.browserMode() == BrowserMode.OFF) {
            throw ApiException.invalid(BROWSER_MODE_OFF);
        }
    }

    /** The type is fixed: the configuration, queued runs and the history all depend on it. */
    @Transactional
    public SyntheticCheck update(UUID projectId, int id, boolean agent, CheckRequest request) {
        SyntheticCheck saved = found(syntheticCheckRepository.findByIdForUpdate(id)
                .filter(check -> check.projectId().equals(projectId)));
        if (request.config() != null) {
            refuseAgentScript(agent, saved.checkType());
        }
        CheckRequest edit = request.forEditOf(saved);
        requestValidator.check(edit);
        checkConfigValidator.check(edit, saved);
        Instant now = Instant.now();
        // Due at once, so that a new configuration does not wait for the old interval to pass.
        SyntheticCheck check = new SyntheticCheck(id, projectId, edit.name(), saved.checkType(), edit.enabled(),
                edit.intervalSeconds(), edit.timeoutSeconds(), edit.config(), edit.failureThreshold(), saved.currentStatus(),
                saved.consecutiveFailures(), saved.lastRunAt(), saved.lastStateChangeAt(), now, saved.createdAt(), now);
        syntheticCheckRepository.update(check);
        if (saved.enabled() && !check.enabled()) {
            checkRunRepository.pauseCheck(id);
        }
        return check;
    }

    /** Runs and incidents go with the check, but a page one of its alerts opened would stay open forever. */
    @Transactional
    public void delete(UUID projectId, int id) {
        get(projectId, id);
        // A finishing probe locks the check and then its pages. The other order deadlocks with it.
        syntheticCheckRepository.findByIdForUpdate(id);
        notificationRuleRepository.findByProjectWithChannel(projectId).stream()
                .filter(rule -> rule.ruleType().equals(RuleType.CHECK_DOWN))
                .forEach(rule -> pager.resolveRulePage(rule.id(), "check:" + id));
        syntheticCheckRepository.delete(id, projectId);
    }

    /** Queues a run that does not wait for the schedule. */
    @Transactional
    public void runNow(UUID projectId, int id) {
        SyntheticCheck check = get(projectId, id);
        // Nobody would claim the run, and it would end as a missed result.
        refuseWithoutBrowserMode(check.checkType());
        if (checkRunRepository.hasPendingForCheck(id)) {
            throw ApiException.invalid("A run for this check is already queued.");
        }
        Instant now = Instant.now();
        checkRunRepository.enqueue(CheckRun.queued(check, now, RunLimits.expiry(now, check.intervalSeconds()), now));
        AfterCommit.run(synthetics::wake);
    }
}
