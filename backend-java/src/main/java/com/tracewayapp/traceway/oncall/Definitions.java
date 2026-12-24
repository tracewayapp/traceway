package com.tracewayapp.traceway.oncall;

import static com.tracewayapp.traceway.util.GoQuote.quote;

import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationChannel;
import com.tracewayapp.traceway.alerting.NotificationChannelRepository;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.oncall.OncallModels.EscalationPolicy;
import com.tracewayapp.traceway.oncall.OncallModels.Layer;
import com.tracewayapp.traceway.oncall.OncallModels.PolicyDefinition;
import com.tracewayapp.traceway.oncall.OncallModels.PolicyStep;
import com.tracewayapp.traceway.oncall.OncallModels.Restriction;
import com.tracewayapp.traceway.oncall.OncallModels.ScheduleDefinition;
import com.tracewayapp.traceway.oncall.OncallModels.StepTarget;
import com.tracewayapp.traceway.projects.ProjectRepository;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.jdbi.v3.core.Handle;

/** Parses and validates the JSON documents of schedules and escalation policies ({@code validate.go}, {@code policy.go}). */
@Singleton
final class Definitions {
    private static final int SCHEMA_VERSION = 1;
    private static final int MAX_LAYERS = 20;
    private static final int MAX_USERS = 50;
    private static final int MAX_RESTRICTIONS = 10;
    private static final int MAX_INTERVAL_DAYS = 365;
    private static final int MAX_STEPS = 10;
    private static final int MAX_TARGETS = 10;
    private static final int MAX_DELAY_MINUTES = 1440;
    private static final int MAX_REPEATS = 5;

    private final ScheduleRepository scheduleRepository;
    private final TeamRepository teamRepository;
    private final OrganizationRepository organizationRepository;
    private final NotificationChannelRepository notificationChannelRepository;
    private final ProjectRepository projectRepository;
    private final EscalationPolicyRepository escalationPolicyRepository;

    @Inject
    Definitions(ScheduleRepository scheduleRepository, TeamRepository teamRepository,
            OrganizationRepository organizationRepository, NotificationChannelRepository notificationChannelRepository,
            ProjectRepository projectRepository, EscalationPolicyRepository escalationPolicyRepository) {
        this.scheduleRepository = scheduleRepository;
        this.teamRepository = teamRepository;
        this.organizationRepository = organizationRepository;
        this.notificationChannelRepository = notificationChannelRepository;
        this.projectRepository = projectRepository;
        this.escalationPolicyRepository = escalationPolicyRepository;
    }

    private static <T> T decode(RawJson raw, Class<T> type, String what) throws InvalidException {
        try {
            return RawJson.decode(raw == null || raw.text().isEmpty() ? RawJson.EMPTY_OBJECT : raw, type);
        } catch (IOException e) {
            throw new InvalidException("The " + what + " definition is not valid JSON.");
        }
    }

    private static void version(int version, String what) throws InvalidException {
        if (version != 0 && version != SCHEMA_VERSION) {
            throw new InvalidException("Unsupported " + what + " schemaVersion " + version
                    + ", this server supports schemaVersion " + SCHEMA_VERSION + ".");
        }
    }

    /** Validates a schedule; layers without an id get one. */
    static ScheduleDefinition schedule(RawJson raw) throws InvalidException {
        ScheduleDefinition def = decode(raw, ScheduleDefinition.class, "schedule");
        version(def.schemaVersion(), "schedule");
        List<Layer> layers = def.layers() == null ? List.of() : def.layers();
        if (layers.size() > MAX_LAYERS) {
            throw new InvalidException("A schedule can have at most " + MAX_LAYERS + " layers.");
        }
        List<Layer> valid = new ArrayList<>();
        for (Layer layer : layers) {
            Layer l = layer == null ? new Layer("", "", "", "", 0, 0, "", null, null) : layer;
            if (l.userIds() != null && l.userIds().contains(null)) {
                l = l.withUserIds(l.userIds().stream().map(id -> id == null ? 0 : id).toList());
            }
            validate(l, valid.size() + 1);
            valid.add(l.id().isEmpty() ? l.withId(newLayerId()) : l);
        }
        return new ScheduleDefinition(SCHEMA_VERSION, valid);
    }

    static String newLayerId() {
        return "l_" + HexFormat.of().formatHex(AuthTokens.randomBytes(4));
    }

    private static void validate(Layer layer, int number) throws InvalidException {
        if (layer.name().isEmpty()) {
            throw new InvalidException("Layer " + number + " needs a name.");
        }
        String name = "Layer " + quote(layer.name());
        switch (layer.rotationType()) {
            case "daily" -> { }
            case "weekly" -> {
                if (layer.handoffDay() < 1 || layer.handoffDay() > 7) {
                    throw new InvalidException(name + " needs a handoff day between Monday and Sunday.");
                }
            }
            case "custom" -> {
                if (layer.intervalDays() < 1 || layer.intervalDays() > MAX_INTERVAL_DAYS) {
                    throw new InvalidException(name + " needs a rotation interval between 1 and " + MAX_INTERVAL_DAYS + " days.");
                }
            }
            default -> throw new InvalidException(name + " has an unknown rotation type " + quote(layer.rotationType()) + ".");
        }
        if (Calendar.parseTime(layer.handoffTime()) == null) {
            throw new InvalidException(name + " needs a handoff time in HH:MM format.");
        }
        if (Calendar.parseDate(layer.rotationStart()) == null) {
            throw new InvalidException(name + " needs a rotation start date in YYYY-MM-DD format.");
        }
        List<Integer> users = layer.userIds() == null ? List.of() : layer.userIds();
        if (users.isEmpty()) {
            throw new InvalidException(name + " needs at least one member.");
        }
        if (users.size() > MAX_USERS) {
            throw new InvalidException(name + " can have at most " + MAX_USERS + " members.");
        }
        if (new HashSet<>(users).size() < users.size()) {
            throw new InvalidException(name + " lists the same member twice.");
        }
        List<Restriction> restrictions = layer.restrictions() == null ? List.of() : layer.restrictions();
        if (restrictions.size() > MAX_RESTRICTIONS) {
            throw new InvalidException(name + " can have at most " + MAX_RESTRICTIONS + " restrictions.");
        }
        for (Restriction r : restrictions) {
            validate(r == null ? new Restriction("", "", "", 0, 0) : r, name);
        }
    }

    private static void validate(Restriction r, String name) throws InvalidException {
        if (!r.type().equals("daily") && !r.type().equals("weekly")) {
            throw new InvalidException(name + " has a restriction with unknown type " + quote(r.type()) + ".");
        }
        if (Calendar.parseTime(r.startTime()) == null) {
            throw new InvalidException(name + " has a restriction start time that is not HH:MM.");
        }
        if (Calendar.parseTime(r.endTime()) == null) {
            throw new InvalidException(name + " has a restriction end time that is not HH:MM.");
        }
        if (r.type().equals("weekly") && (r.startDay() < 1 || r.startDay() > 7 || r.endDay() < 1 || r.endDay() > 7)) {
            throw new InvalidException(name + " has a weekly restriction with days outside Monday..Sunday.");
        }
    }

    /** Parses without looking at the targets: a stored snapshot may name ones that are gone. */
    static PolicyDefinition policy(RawJson raw) throws InvalidException {
        PolicyDefinition def = decode(raw, PolicyDefinition.class, "escalation policy");
        version(def.schemaVersion(), "escalation policy");
        List<PolicyStep> steps = def.steps() == null ? null : def.steps().stream().map(step -> {
            PolicyStep s = step == null ? new PolicyStep(null, 0) : step;
            return new PolicyStep(s.targets() == null ? null
                    : s.targets().stream().map(t -> t == null ? new StepTarget("", 0) : t).toList(), s.delayMinutes());
        }).toList();
        return new PolicyDefinition(SCHEMA_VERSION, steps, def.repeatCount(), def.urgency());
    }

    /** Parses and validates a policy, its targets included. */
    PolicyDefinition validPolicy(Handle tx, int organizationId, RawJson raw) throws InvalidException {
        PolicyDefinition def = policy(raw);
        List<PolicyStep> steps = def.steps() == null ? List.of() : def.steps();
        if (steps.isEmpty()) {
            throw new InvalidException("An escalation policy needs at least one step.");
        }
        if (steps.size() > MAX_STEPS) {
            throw new InvalidException("An escalation policy can have at most " + MAX_STEPS + " steps.");
        }
        if (def.repeatCount() < 0 || def.repeatCount() > MAX_REPEATS) {
            throw new InvalidException("The repeat count must be between 0 and " + MAX_REPEATS + ".");
        }
        if (!Set.of("", "auto", "high", "low").contains(def.urgency())) {
            throw new InvalidException("The urgency must be auto, high, or low.");
        }
        for (int i = 0; i < steps.size(); i++) {
            PolicyStep step = steps.get(i);
            String name = "Step " + (i + 1);
            if (step.targets() == null || step.targets().isEmpty()) {
                throw new InvalidException(name + " needs at least one target.");
            }
            if (step.targets().size() > MAX_TARGETS) {
                throw new InvalidException(name + " can have at most " + MAX_TARGETS + " targets.");
            }
            if (step.delayMinutes() < 1 || step.delayMinutes() > MAX_DELAY_MINUTES) {
                throw new InvalidException(name + " needs a delay between 1 and " + MAX_DELAY_MINUTES + " minutes.");
            }
            for (StepTarget target : step.targets()) {
                validate(tx, organizationId, name, target);
            }
        }
        return def;
    }

    private void validate(Handle tx, int organizationId, String step, StepTarget target) throws InvalidException {
        switch (target.type()) {
            case "schedule" -> {
                if (scheduleRepository.findById(tx, target.id()).filter(s -> s.organizationId() == organizationId).isEmpty()) {
                    throw new InvalidException(step + " references a schedule that does not exist in this organization.");
                }
            }
            case "team" -> {
                if (teamRepository.findById(tx, target.id()).filter(t -> t.organizationId() == organizationId).isEmpty()) {
                    throw new InvalidException(step + " references a team that does not exist in this organization.");
                }
            }
            case "user" -> {
                if (organizationRepository.getUserRole(tx, organizationId, target.id()).isEmpty()) {
                    throw new InvalidException(step + " references a user who is not a member of this organization.");
                }
            }
            case "channel" -> {
                NotificationChannel channel = notificationChannelRepository.findById(tx, target.id()).orElseThrow(
                        () -> new InvalidException(step + " references a notification channel that does not exist."));
                if (channel.channelType().equals("escalation")) {
                    throw new InvalidException(step + " cannot target an escalation channel.");
                }
                if (projectRepository.findById(tx, channel.projectId())
                        .filter(p -> Objects.equals(p.organizationId(), organizationId)).isEmpty()) {
                    throw new InvalidException(step + " references a notification channel outside this organization.");
                }
            }
            default -> throw new InvalidException(step + " has an unknown target type " + quote(target.type()) + ".");
        }
    }

    /** The organization's policies that target any of the ids, which guards deleting them. */
    List<String> policiesReferencing(Handle tx, int organizationId, String targetType, Collection<Integer> ids) {
        List<String> names = new ArrayList<>();
        if (ids.isEmpty()) {
            return names;
        }
        for (EscalationPolicy policy : escalationPolicyRepository.findByOrganization(tx, organizationId)) {
            boolean references;
            try {
                List<PolicyStep> steps = policy(policy.definition()).steps();
                references = steps != null && steps.stream().anyMatch(s -> s.targets() != null
                        && s.targets().stream().anyMatch(t -> t.type().equals(targetType) && ids.contains(t.id())));
            } catch (InvalidException e) {
                // It cannot be checked, so it counts.
                references = true;
            }
            if (references) {
                names.add(policy.name());
            }
        }
        return names;
    }

    /**
     * The page urgency of a policy's setting: automatic makes critical pages high and everything else low. No severity
     * counts as critical, as in the page message.
     */
    static String urgency(String policyUrgency, String severity) {
        if (policyUrgency.equals(OncallModels.HIGH) || policyUrgency.equals(OncallModels.LOW)) {
            return policyUrgency;
        }
        return severity.isEmpty() || severity.equals("critical") ? OncallModels.HIGH : OncallModels.LOW;
    }
}
