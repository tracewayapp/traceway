package com.tracewayapp.traceway.services.sdkconfig;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.db.AfterCommit;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigPreviewRequest;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigPreviewResponse;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigPreviewResponse.MatchedRule;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigRuleRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.sdkconfig.SdkCapture;
import com.tracewayapp.traceway.models.sdkconfig.SdkConfigRule;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.SdkConfigRepository;
import com.tracewayapp.traceway.services.ingest.IngestPermissions;
import com.tracewayapp.traceway.services.sdkconfig.document.Conditions;
import com.tracewayapp.traceway.services.sdkconfig.document.Evaluation;
import com.tracewayapp.traceway.services.sdkconfig.document.InvalidDocumentException;
import com.tracewayapp.traceway.services.sdkconfig.document.RenderedSettings;
import com.tracewayapp.traceway.services.sdkconfig.document.Settings;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.Uuids;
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
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The rules that tell the SDKs of a project what to record. {@link SdkCaptureService} starts the captures on demand. */
@Service
public class SdkConfigService {
    /** The attribute that names one installation of an app or one browser. */
    static final String INSTANCE_ID = "service.instance.id";
    private static final int MAX_RULES = 50;
    private static final int MAX_NAME_BYTES = 100;

    private final SdkConfigRepository sdkConfigRepository;
    private final ProjectRepository projectRepository;
    private final IngestPermissions ingestPermissions;
    private final SdkConfigCache sdkConfigCache;
    private final long heartbeatSeconds;

    SdkConfigService(SdkConfigRepository sdkConfigRepository, ProjectRepository projectRepository,
            IngestPermissions ingestPermissions, SdkConfigCache sdkConfigCache, Config config) {
        this.sdkConfigRepository = sdkConfigRepository;
        this.projectRepository = projectRepository;
        this.ingestPermissions = ingestPermissions;
        this.sdkConfigCache = sdkConfigCache;
        this.heartbeatSeconds = config.server().heartbeatSeconds();
    }

    /** How often a client asks for its configuration while nothing special goes on. */
    public long heartbeatSeconds() {
        return heartbeatSeconds;
    }

    /** Refuses a project whose SDK takes no remote configuration. */
    public void requireConfigurable(UUID projectId) {
        configurable(projectId);
    }

    private Project configurable(UUID projectId) {
        return projectRepository.findById(projectId).filter(project -> SdkFrameworks.supportsRemoteConfig(project.framework()))
                .orElseThrow(() -> ApiException.forbidden("Remote SDK configuration is only available for browser, Flutter, iOS, "
                        + "Android and React Native projects"));
    }

    public List<SdkConfigRule> rules(UUID projectId) {
        return sdkConfigRepository.listRules(projectId);
    }

    /** Adds a rule after the others. */
    @Transactional
    public SdkConfigRule create(UUID projectId, int userId, SdkConfigRuleRequest request) {
        Definition definition = Definition.of(request);
        sdkConfigRepository.lockProject(projectId);
        List<SdkConfigRule> existing = sdkConfigRepository.listRules(projectId);
        if (existing.size() >= MAX_RULES) {
            throw ApiException.invalid("a project can have at most " + MAX_RULES + " rules");
        }
        int position = existing.isEmpty() ? 0 : existing.getLast().position() + 1;
        Instant now = timestamp();
        SdkConfigRule created = sdkConfigRepository.createRule(new SdkConfigRule(0, projectId, definition.name, position,
                !Boolean.FALSE.equals(request.enabled()), definition.conditions, definition.settings, userId, now, now));
        changed(projectId);
        return created;
    }

    /** @param byAgent whether an agent saves it, which has to name the version its edit started from */
    @Transactional
    public SdkConfigRule update(UUID projectId, long id, boolean byAgent, SdkConfigRuleRequest request) {
        Definition definition = Definition.of(request);
        sdkConfigRepository.lockProject(projectId);
        SdkConfigRule before = rule(projectId, id);
        requireBasedOn(before, request.expectedUpdatedAt(), byAgent);
        SdkConfigRule updated = new SdkConfigRule(before.id(), before.projectId(), definition.name, before.position(),
                Objects.requireNonNullElse(request.enabled(), before.enabled()), definition.conditions, definition.settings,
                before.createdBy(), before.createdAt(), timestamp());
        sdkConfigRepository.updateRule(updated);
        changed(projectId);
        return updated;
    }

    /** Refuses an edit made from another version of the rule than the stored one. */
    private static void requireBasedOn(SdkConfigRule rule, String expectedUpdatedAt, boolean byAgent) {
        if (expectedUpdatedAt.isEmpty()) {
            if (byAgent) {
                throw ApiException.invalid("expectedUpdatedAt is required for agent updates; use updatedAt from the rule list");
            }
            return;
        }
        Instant expected;
        try {
            expected = Json.parseTime(expectedUpdatedAt).toInstant();
        } catch (IllegalArgumentException e) {
            throw ApiException.invalid("expectedUpdatedAt must be an RFC3339 timestamp");
        }
        if (!rule.updatedAt().equals(expected)) {
            throw ApiException.conflict("Rule changed since it was read; list rules again and reapply the change");
        }
    }

    private SdkConfigRule rule(UUID projectId, long id) {
        return sdkConfigRepository.findRule(projectId, id).orElseThrow(() -> ApiException.notFound("Rule not found"));
    }

    @Transactional
    public void delete(UUID projectId, long id) {
        rule(projectId, id);
        sdkConfigRepository.deleteRule(projectId, id);
        changed(projectId);
    }

    /** @param ids every rule of the project in its new order */
    @Transactional
    public void reorder(UUID projectId, List<@Nullable Long> ids) {
        sdkConfigRepository.lockProject(projectId);
        Set<Long> known = sdkConfigRepository.listRules(projectId).stream().map(SdkConfigRule::id).collect(Collectors.toSet());
        if (ids.size() != known.size() || !new HashSet<>(ids).equals(known)) {
            throw ApiException.invalid("ids must list every rule of the project exactly once");
        }
        sdkConfigRepository.setPositions(projectId, ids);
        changed(projectId);
    }

    /** What a client with these attributes gets. It reads the database, so it reflects the last save. */
    @Transactional
    public SdkConfigPreviewResponse preview(UUID projectId, SdkConfigPreviewRequest request) {
        Project project = configurable(projectId);
        Map<String, String> attributes = new HashMap<>(Objects.requireNonNullElse(request.attributes(), Map.of()));
        attributes.values().removeIf(Objects::isNull);
        UUID instance = Uuids.NIL;
        if (!request.instanceUid().isEmpty()) {
            instance = Uuids.parse(request.instanceUid());
            if (instance == null) {
                throw ApiException.invalid("instanceUid must be a UUID");
            }
            if (attributes.getOrDefault(INSTANCE_ID, "").isEmpty()) {
                attributes.put(INSTANCE_ID, request.instanceUid());
            }
        }
        Instant now = Instant.now();
        List<SdkConfigRule> rules = sdkConfigRepository.listRules(projectId);
        List<SdkCapture> captures = sdkConfigRepository.listActiveCaptures(projectId, now);
        Evaluation result = SdkConfigCompiler.compile(rules, captures, now).evaluate(attributes, Uuids.bytes(instance), now);
        RenderedSettings document = RenderedSettings.of(result.settings(), ingestPermissions.of(project));
        Map<String, MatchedRule> byKey = rules.stream().collect(Collectors.toMap(
                rule -> SdkConfigCompiler.ruleKey(rule.id()), rule -> new MatchedRule(rule.id(), rule.name())));
        return new SdkConfigPreviewResponse(document.hexHash(), result.heartbeatSeconds(heartbeatSeconds),
                result.matchedCaptures(), result.matchedRules().stream().map(byKey::get).toList(),
                new RawJson(new String(document.body(), StandardCharsets.UTF_8)));
    }

    private void changed(UUID projectId) {
        AfterCommit.run(() -> sdkConfigCache.invalidate(projectId));
    }

    /**
     * To the microsecond, because PostgreSQL stores no more: a finer updatedAt in an answer would never equal the stored
     * one, so an agent sending it back would get a 409.
     */
    private static Instant timestamp() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    /** The documents of a rule re-encoded, so stored rows always parse and the same rule always gives the same bytes and hash. */
    private record Definition(String name, RawJson conditions, RawJson settings) {
        static Definition of(SdkConfigRuleRequest request) {
            String name = Strings.trimSpace(request.name());
            if (name.isEmpty() || Strings.utf8Length(request.name()) > MAX_NAME_BYTES) {
                throw ApiException.invalid("name is required and must be at most 100 characters");
            }
            try {
                RawJson conditions = Conditions.parse(request.conditions()).toJson();
                RawJson settings = Settings.parse(request.settings()).toJson();
                // A document that changes meaning when re-encoded would be saved and then skipped by every poll.
                Settings.parse(settings);
                Conditions.parse(conditions);
                return new Definition(name, conditions, settings);
            } catch (InvalidDocumentException e) {
                throw ApiException.invalid(e.getMessage());
            }
        }
    }
}
