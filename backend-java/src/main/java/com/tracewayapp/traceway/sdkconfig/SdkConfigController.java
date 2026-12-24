package com.tracewayapp.traceway.sdkconfig;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.auth.BearerIdentity;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.ingest.IngestPermission;
import com.tracewayapp.traceway.ingest.IngestPermissions;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.sdkconfig.document.CaptureActions;
import com.tracewayapp.traceway.sdkconfig.document.Condition;
import com.tracewayapp.traceway.sdkconfig.document.Conditions;
import com.tracewayapp.traceway.sdkconfig.document.Evaluation;
import com.tracewayapp.traceway.sdkconfig.document.InvalidDocumentException;
import com.tracewayapp.traceway.sdkconfig.document.RenderedSettings;
import com.tracewayapp.traceway.sdkconfig.document.Settings;
import com.tracewayapp.traceway.util.GoStrings;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** The dashboard's side of remote SDK config: rules, their preview and on-demand captures. */
@Singleton
final class SdkConfigController {
    private static final int MAX_RULES = 50;
    private static final int MAX_ACTIVE_CAPTURES = 20;
    private static final int MAX_NAME_BYTES = 100;
    private static final int MAX_CAPTURE_MINUTES = 24 * 60;
    private static final int MAX_LOOKBACK_SECONDS = 24 * 60 * 60;
    private static final double DEFAULT_LOOKBACK_SECONDS = 600;
    private static final int CAPTURE_LIST_LIMIT = 50;
    private static final int MAX_TARGET_KEY_BYTES = 128;
    private static final int MAX_TARGET_VALUE_BYTES = 256;
    private static final String INSTANCE_ID = "service.instance.id";

    private final SdkConfigRepository sdkConfigRepository;
    private final IngestPermissions ingestPermissions;
    private final ProjectRepository projectRepository;
    private final SdkConfigCache sdkConfigCache;
    private final long heartbeatSeconds;

    @Inject
    SdkConfigController(SdkConfigRepository sdkConfigRepository, IngestPermissions ingestPermissions,
            ProjectRepository projectRepository, SdkConfigCache sdkConfigCache, Config config) {
        this.sdkConfigRepository = sdkConfigRepository;
        this.ingestPermissions = ingestPermissions;
        this.projectRepository = projectRepository;
        this.sdkConfigCache = sdkConfigCache;
        this.heartbeatSeconds = config.opampHeartbeatSeconds();
    }

    // ---- requests and responses ----------------------------------------------------------------------------

    record RuleRequest(String expectedUpdatedAt, String name, Boolean enabled, RawJson conditions, RawJson settings) {}

    record ReorderRequest(List<Long> ids) {}

    record PreviewRequest(Map<String, String> attributes, String instanceUid) {}

    record MatchedRule(long id, String name) {}

    record CaptureTarget(String kind, String key, String value) {
        static final CaptureTarget NONE = new CaptureTarget("", "", "");

        /** The attribute clients are matched on, "" for an unknown kind. */
        String attribute() {
            return switch (kind) {
                case "instance" -> INSTANCE_ID;
                case "user" -> "user.id";
                case "session" -> "session.id";
                case "attribute" -> key;
                default -> "";
            };
        }
    }

    record CaptureRequest(CaptureTarget target, int durationMinutes, Double lookbackSeconds, Boolean replay, String label) {}

    record CaptureView(@JsonUnwrapped SdkCapture capture, boolean active, String status) {
        static CaptureView of(SdkCapture capture, Instant now) {
            return new CaptureView(capture, capture.isActive(now), capture.status(now));
        }
    }

    /** A rule's documents re-encoded, so stored rows always parse and the same rule always gives the same bytes and hash. */
    private record CanonicalRule(String name, RawJson conditions, RawJson settings) {
        static CanonicalRule of(RuleRequest request) throws InvalidDocumentException {
            String name = GoStrings.trimSpace(request.name);
            if (name.isEmpty() || GoStrings.utf8Length(request.name) > MAX_NAME_BYTES) {
                throw new InvalidDocumentException("name is required and must be at most 100 characters");
            }
            RawJson conditions = Conditions.parse(request.conditions).toJson();
            RawJson settings = Settings.parse(request.settings).toJson();
            // A document that changes meaning when re-encoded would be saved and then skipped by every poll.
            Settings.parse(settings);
            Conditions.parse(conditions);
            return new CanonicalRule(name, conditions, settings);
        }
    }

    // ---- rules ---------------------------------------------------------------------------------------------

    void listRules(Ctx c) {
        Project project = project(c);
        if (project == null) {
            return;
        }
        List<SdkConfigRule> rules = sdkConfigRepository.listRules(Db.tx(c), project.id());
        c.json(200, GoJson.h("data", rules, "heartbeatIntervalSeconds", heartbeatSeconds));
    }

    void createRule(Ctx c) throws Exception {
        Project project = project(c);
        RuleRequest request = project == null ? null : bind(c, RuleRequest.class);
        CanonicalRule rule = request == null ? null : canonical(c, request);
        if (rule == null) {
            return;
        }
        Handle tx = Db.tx(c);
        SdkConfigRepository repository = sdkConfigRepository;
        repository.lockProject(tx, project.id());
        List<SdkConfigRule> existing = repository.listRules(tx, project.id());
        if (existing.size() >= MAX_RULES) {
            c.json(422, GoJson.error("a project can have at most " + MAX_RULES + " rules"));
            return;
        }
        int position = existing.isEmpty() ? 0 : existing.getLast().position() + 1;
        Instant now = timestamp();
        SdkConfigRule created = repository.createRule(tx, new SdkConfigRule(0, project.id(), rule.name, position,
                !Boolean.FALSE.equals(request.enabled), rule.conditions, rule.settings, AuthContext.userId(c), now, now));
        invalidateOnCommit(c, project.id());
        c.json(201, created);
    }

    void updateRule(Ctx c) throws Exception {
        Project project = project(c);
        Long id = project == null ? null : ruleId(c);
        RuleRequest request = id == null ? null : bind(c, RuleRequest.class);
        CanonicalRule change = request == null ? null : canonical(c, request);
        if (change == null) {
            return;
        }
        Handle tx = Db.tx(c);
        SdkConfigRepository repository = sdkConfigRepository;
        repository.lockProject(tx, project.id());
        SdkConfigRule rule = repository.findRule(tx, project.id(), id).orElse(null);
        if (rule == null) {
            c.json(404, GoJson.error("Rule not found"));
            return;
        }
        if (!isBasedOn(c, request.expectedUpdatedAt, rule)) {
            return;
        }
        SdkConfigRule updated = new SdkConfigRule(rule.id(), rule.projectId(), change.name, rule.position(),
                Objects.requireNonNullElse(request.enabled, rule.enabled()), change.conditions, change.settings,
                rule.createdBy(), rule.createdAt(), timestamp());
        repository.updateRule(tx, updated);
        invalidateOnCommit(c, project.id());
        c.json(200, updated);
    }

    /** Refuses an edit made from another version of the rule than the stored one; an agent has to name its version. */
    private static boolean isBasedOn(Ctx c, String expectedUpdatedAt, SdkConfigRule rule) {
        if (expectedUpdatedAt.isEmpty()) {
            BearerIdentity identity = AuthContext.identity(c);
            if (identity != null && identity.isAgent()) {
                c.json(422, GoJson.error("expectedUpdatedAt is required for agent updates; use updatedAt from the rule list"));
                return false;
            }
            return true;
        }
        Instant expected;
        try {
            expected = GoJson.parseTime(expectedUpdatedAt).toInstant();
        } catch (IllegalArgumentException e) {
            c.json(422, GoJson.error("expectedUpdatedAt must be an RFC3339 timestamp"));
            return false;
        }
        if (!rule.updatedAt().equals(expected)) {
            c.json(409, GoJson.error("Rule changed since it was read; list rules again and reapply the change"));
            return false;
        }
        return true;
    }

    void deleteRule(Ctx c) {
        Project project = project(c);
        Long id = project == null ? null : ruleId(c);
        if (id == null) {
            return;
        }
        Handle tx = Db.tx(c);
        if (sdkConfigRepository.findRule(tx, project.id(), id).isEmpty()) {
            c.json(404, GoJson.error("Rule not found"));
            return;
        }
        sdkConfigRepository.deleteRule(tx, project.id(), id);
        invalidateOnCommit(c, project.id());
        c.json(200, Map.of());
    }

    void reorderRules(Ctx c) throws Exception {
        Project project = project(c);
        ReorderRequest request = project == null ? null : bind(c, ReorderRequest.class);
        if (request == null) {
            return;
        }
        Handle tx = Db.tx(c);
        SdkConfigRepository repository = sdkConfigRepository;
        repository.lockProject(tx, project.id());
        List<Long> ids = Objects.requireNonNullElse(request.ids, List.of());
        Set<Long> known = repository.listRules(tx, project.id()).stream().map(SdkConfigRule::id).collect(Collectors.toSet());
        if (ids.size() != known.size() || !new HashSet<>(ids).equals(known)) {
            c.json(422, GoJson.error("ids must list every rule of the project exactly once"));
            return;
        }
        repository.setPositions(tx, project.id(), ids);
        invalidateOnCommit(c, project.id());
        c.json(200, Map.of());
    }

    /** Shows the document a client with these attributes gets. It reads the database, so it reflects the last save. */
    void preview(Ctx c) throws Exception {
        Project project = project(c);
        PreviewRequest request = project == null ? null : bind(c, PreviewRequest.class);
        if (request == null) {
            return;
        }
        Map<String, String> attributes = new HashMap<>(Objects.requireNonNullElse(request.attributes, Map.of()));
        UUID instance = Uuids.NIL;
        if (!request.instanceUid.isEmpty()) {
            instance = Uuids.parse(request.instanceUid);
            if (instance == null) {
                c.json(422, GoJson.error("instanceUid must be a UUID"));
                return;
            }
            if (Objects.requireNonNullElse(attributes.get(INSTANCE_ID), "").isEmpty()) {
                attributes.put(INSTANCE_ID, request.instanceUid);
            }
        }
        Handle tx = Db.tx(c);
        Instant now = Instant.now();
        List<SdkConfigRule> rules = sdkConfigRepository.listRules(tx, project.id());
        List<SdkCapture> captures = sdkConfigRepository.listActiveCaptures(tx, project.id(), now);
        attributes.values().removeIf(Objects::isNull);
        Evaluation result = SdkConfigCompiler.compile(rules, captures, now).evaluate(attributes, Uuids.bytes(instance), now);
        IngestPermission plan = ingestPermissions.of(project);
        RenderedSettings document =
                RenderedSettings.of(result.settings().limitedTo(plan.exceptions(), plan.data(), plan.replay()));
        Map<String, MatchedRule> byKey = rules.stream().collect(Collectors.toMap(
                rule -> SdkConfigCompiler.ruleKey(rule.id()), rule -> new MatchedRule(rule.id(), rule.name())));
        c.json(200, GoJson.h(
                "settings", new RawJson(new String(document.body(), StandardCharsets.UTF_8)),
                "configHash", document.hexHash(),
                "matchedRules", result.matchedRules().stream().map(byKey::get).toList(),
                "matchedCaptures", result.matchedCaptures(),
                "heartbeatIntervalSeconds", result.heartbeatSeconds(heartbeatSeconds)));
    }

    // ---- captures ------------------------------------------------------------------------------------------

    void listCaptures(Ctx c) {
        Project project = project(c);
        if (project == null) {
            return;
        }
        List<SdkCapture> captures = sdkConfigRepository.listCaptures(Db.tx(c), project.id(), CAPTURE_LIST_LIMIT);
        Instant now = Instant.now();
        c.json(200, GoJson.h("data", captures.stream().map(capture -> CaptureView.of(capture, now)).toList(),
                "heartbeatIntervalSeconds", heartbeatSeconds));
    }

    void createCapture(Ctx c) throws Exception {
        Project project = project(c);
        CaptureRequest request = project == null ? null : bind(c, CaptureRequest.class);
        if (request == null) {
            return;
        }
        CaptureTarget target = Objects.requireNonNullElse(request.target, CaptureTarget.NONE);
        String key = target.attribute();
        String value = GoStrings.trimSpace(target.value);
        if (key.isEmpty() || value.isEmpty() || GoStrings.utf8Length(key) > MAX_TARGET_KEY_BYTES
                || GoStrings.utf8Length(value) > MAX_TARGET_VALUE_BYTES) {
            c.json(422, GoJson.error("target needs a kind (instance, user, session or attribute with a key) and a value"));
            return;
        }
        if (request.durationMinutes < 1 || request.durationMinutes > MAX_CAPTURE_MINUTES) {
            c.json(422, GoJson.error("durationMinutes must be between 1 and " + MAX_CAPTURE_MINUTES));
            return;
        }
        double lookback = Objects.requireNonNullElse(request.lookbackSeconds, DEFAULT_LOOKBACK_SECONDS);
        if (lookback < 0 || lookback > MAX_LOOKBACK_SECONDS) {
            c.json(422, GoJson.error("lookbackSeconds must be between 0 and " + MAX_LOOKBACK_SECONDS));
            return;
        }
        Handle tx = Db.tx(c);
        SdkConfigRepository repository = sdkConfigRepository;
        repository.lockProject(tx, project.id());
        Instant now = Instant.now();
        if (repository.listActiveCaptures(tx, project.id(), now).size() >= MAX_ACTIVE_CAPTURES) {
            c.json(422, GoJson.error("a project can have at most " + MAX_ACTIVE_CAPTURES + " active captures"));
            return;
        }
        String label = GoStrings.trimSpace(request.label);
        SdkCapture capture = new SdkCapture(null, null, null, Uuids.timeOrdered(), project.id(),
                label.isEmpty() ? key + " = " + value : label,
                new Conditions(List.of(Condition.equalTo(key, value)), null).toJson(),
                RawJson.of(new CaptureActions(lookback, List.of("*"), !Boolean.FALSE.equals(request.replay))),
                now.plus(request.durationMinutes, ChronoUnit.MINUTES), null, AuthContext.userId(c), now);
        repository.createCapture(tx, capture);
        invalidateOnCommit(c, project.id());
        c.json(201, CaptureView.of(capture, now));
    }

    void cancelCapture(Ctx c) {
        Project project = project(c);
        if (project == null) {
            return;
        }
        UUID id = Uuids.parse(c.param("id"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid capture id"));
            return;
        }
        sdkConfigRepository.cancelCapture(Db.tx(c), project.id(), id, Instant.now());
        invalidateOnCommit(c, project.id());
        c.json(200, Map.of());
    }

    // ---- shared --------------------------------------------------------------------------------------------

    /** The project of the request, or null once a 403 says that its SDK takes no remote configuration. */
    private Project project(Ctx c) {
        Project project = projectRepository.findById(Db.tx(c), AuthContext.projectId(c)).orElse(null);
        if (project == null || !SdkFrameworks.supportsRemoteConfig(project.framework())) {
            c.json(403, GoJson.error("Remote SDK configuration is only available for browser, Flutter, iOS, Android and React Native projects"));
            return null;
        }
        return project;
    }

    /** The decoded body, or null once the request is answered. */
    private static <T> T bind(Ctx c, Class<T> type) {
        try {
            return c.bindJson(type);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return null;
        }
    }

    private static CanonicalRule canonical(Ctx c, RuleRequest request) {
        try {
            return CanonicalRule.of(request);
        } catch (InvalidDocumentException e) {
            c.json(422, GoJson.error(e.getMessage()));
            return null;
        }
    }

    private static Long ruleId(Ctx c) {
        try {
            return Long.parseLong(c.param("id"));
        } catch (NumberFormatException e) {
            c.json(400, GoJson.error("Invalid rule id"));
            return null;
        }
    }

    /**
     * To the microsecond, because PostgreSQL stores no more: a finer updatedAt in an answer would never equal the stored
     * one, so an agent sending it back would get a 409.
     */
    private static Instant timestamp() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private void invalidateOnCommit(Ctx c, UUID projectId) {
        Db.onCommit(c, () -> sdkConfigCache.invalidate(projectId));
    }
}
