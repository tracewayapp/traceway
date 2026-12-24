package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.Models.OrganizationMember;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.oncall.OncallModels.Layer;
import com.tracewayapp.traceway.oncall.OncallModels.OncallOverride;
import com.tracewayapp.traceway.oncall.OncallModels.OncallSchedule;
import com.tracewayapp.traceway.oncall.OncallModels.ScheduleDefinition;
import com.tracewayapp.traceway.oncall.OncallModels.TeamWithCounts;
import com.tracewayapp.traceway.oncall.OncallService.OncallUser;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import com.tracewayapp.traceway.util.GoTime;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.jdbi.v3.core.Handle;

/** {@code oncall.controller.go}: schedules, overrides, the rendered timeline and who is on call now. */
@Singleton
final class OncallController {
    private static final Duration MAX_OVERRIDE = Duration.ofDays(30);
    private static final Duration MAX_TIMELINE = Duration.ofDays(62);
    private static final Duration LOOKAHEAD = Duration.ofDays(35);
    /** Go's zero {@code time.Time}. */
    private static final Instant ZERO = Instant.parse("0001-01-01T00:00:00Z");

    private final ScheduleRepository scheduleRepository;
    private final TeamRepository teamRepository;
    private final OrganizationRepository organizationRepository;
    private final Definitions definitions;
    private final OncallService oncallService;

    @Inject
    OncallController(ScheduleRepository scheduleRepository, TeamRepository teamRepository,
            OrganizationRepository organizationRepository, Definitions definitions, OncallService oncallService) {
        this.scheduleRepository = scheduleRepository;
        this.teamRepository = teamRepository;
        this.organizationRepository = organizationRepository;
        this.definitions = definitions;
        this.oncallService = oncallService;
    }

    record ScheduleRequest(int teamId, String name, String description, String timezone, RawJson definition) {}

    record OverrideRequest(int userId, Instant startAt, Instant endAt) {
        OverrideRequest {
            startAt = startAt == null ? ZERO : startAt;
            endAt = endAt == null ? ZERO : endAt;
        }
    }

    record UserInfo(String name, String email) {}

    record LayerTimeline(String id, String name, List<Shift> shifts) {}

    record ScheduleNow(int id, String name, List<OncallUser> oncall, Instant until, OncallUser nextUp, Instant nextAt) {}

    record TeamNow(TeamWithCounts team, List<ScheduleNow> schedules) {}

    void listSchedules(Ctx c) {
        c.json(200, GoJson.h("schedules", scheduleRepository.listByOrganization(Db.tx(c), AuthContext.organizationId(c))));
    }

    void createSchedule(Ctx c) {
        Instant now = Instant.now();
        OncallSchedule s = bind(c, new OncallSchedule(0, AuthContext.organizationId(c), 0, "", "", "", null,
                AuthContext.userId(c), now, now));
        if (s != null) {
            int id = scheduleRepository.create(Db.tx(c), s);
            c.json(201, new OncallSchedule(id, s.organizationId(), s.teamId(), s.name(), s.description(), s.timezone(),
                    s.definition(), s.createdBy(), s.createdAt(), s.updatedAt()));
        }
    }

    void getSchedule(Ctx c) {
        OncallSchedule schedule = load(c);
        if (schedule != null) {
            Instant now = Instant.now();
            c.json(200, GoJson.h("schedule", schedule,
                    "overrides", scheduleRepository.overrides(Db.tx(c), schedule.id(), now, now.plus(MAX_OVERRIDE))));
        }
    }

    void updateSchedule(Ctx c) {
        OncallSchedule existing = load(c);
        OncallSchedule schedule = existing == null ? null : bind(c, existing);
        if (schedule != null) {
            scheduleRepository.update(Db.tx(c), schedule);
            c.json(200, schedule);
        }
    }

    /** The schedule with the request's values, or null when the request was rejected. */
    private OncallSchedule bind(Ctx c, OncallSchedule schedule) {
        ScheduleRequest request = Bodies.bind(c, ScheduleRequest.class, "Invalid request body");
        if (request == null) {
            return null;
        }
        try {
            return valid(Db.tx(c), schedule, request);
        } catch (InvalidException e) {
            c.json(422, GoJson.error(e.getMessage()));
            return null;
        }
    }

    private OncallSchedule valid(Handle tx, OncallSchedule schedule, ScheduleRequest request) throws InvalidException {
        int organizationId = schedule.organizationId();
        if (request.name.isEmpty()) {
            throw new InvalidException("A schedule name is required.");
        }
        if (GoStrings.utf8Length(request.name) > 100) {
            throw new InvalidException("The schedule name can be at most 100 characters.");
        }
        if (teamRepository.findById(tx, request.teamId).filter(t -> t.organizationId() == organizationId).isEmpty()) {
            throw new InvalidException("The schedule must belong to a team in this organization.");
        }
        if (scheduleRepository.findByName(tx, organizationId, request.name).filter(s -> s.id() != schedule.id()).isPresent()) {
            throw new InvalidException("A schedule with this name already exists.");
        }
        String timezone = request.timezone;
        if (timezone.isEmpty()) {
            timezone = organizationRepository.findById(tx, organizationId).map(Organization::timezone)
                    .filter(z -> !z.isEmpty()).orElse("UTC");
        }
        String problem = GoTime.timezoneProblem(timezone);
        if (problem != null) {
            throw new InvalidException(problem);
        }
        ScheduleDefinition def = Definitions.schedule(request.definition);
        var members = oncallService.members(tx, organizationId).keySet();
        for (Layer layer : def.layers()) {
            if (!members.containsAll(layer.userIds())) {
                throw new InvalidException("Layer \"" + layer.name() + "\" includes someone who is not a member of the organization.");
            }
        }
        return new OncallSchedule(schedule.id(), organizationId, request.teamId, request.name, request.description, timezone,
                RawJson.of(def), schedule.createdBy(), schedule.createdAt(), Instant.now());
    }

    void deleteSchedule(Ctx c) {
        OncallSchedule schedule = load(c);
        if (schedule == null) {
            return;
        }
        Handle tx = Db.tx(c);
        List<String> policies = definitions.policiesReferencing(tx, schedule.organizationId(), "schedule", List
                .of(schedule.id()));
        if (!policies.isEmpty()) {
            c.json(422, GoJson.error("This schedule is used by escalation policy(ies): " + String.join(", ", policies)
                    + ". Remove those steps first."));
            return;
        }
        scheduleRepository.delete(tx, schedule.id());
        c.json(200, GoJson.h("message", "Schedule deleted"));
    }

    void timeline(Ctx c) {
        OncallSchedule schedule = load(c);
        if (schedule == null) {
            return;
        }
        Instant from = queryTime(c, "from");
        Instant to = from == null ? null : queryTime(c, "to");
        if (to == null) {
            c.json(400, GoJson.error("Invalid or missing " + (from == null ? "from" : "to") + " parameter"));
            return;
        }
        if (!from.isBefore(to)) {
            c.json(400, GoJson.error("from must be before to"));
            return;
        }
        if (Duration.between(from, to).compareTo(MAX_TIMELINE) > 0) {
            c.json(400, GoJson.error("The timeline range can span at most 62 days"));
            return;
        }
        ScheduleDefinition def;
        try {
            def = Definitions.schedule(schedule.definition());
        } catch (InvalidException e) {
            c.abortWithError(500, new IllegalStateException("stored definition of schedule " + schedule.id() + " failed to parse", e));
            return;
        }
        Handle tx = Db.tx(c);
        ZoneId zone = OncallService.zone(schedule);
        List<LayerTimeline> layers = def.layers().stream()
                .map(l -> new LayerTimeline(l.id(), l.name(), ScheduleResolver.layer(l, zone, from, to))).toList();
        List<Shift> shifts = ScheduleResolver.range(def, zone,
                scheduleRepository.overrides(tx, schedule.id(), from, to), from, to);
        TreeSet<Integer> userIds = shifts.stream().map(Shift::userId).collect(Collectors.toCollection(TreeSet::new));
        layers.forEach(l -> l.shifts.forEach(s -> userIds.add(s.userId())));
        Map<Integer, OrganizationMember> members = oncallService.members(tx, schedule.organizationId());
        Map<String, UserInfo> users = new TreeMap<>();
        for (int id : userIds) {
            OrganizationMember m = members.get(id);
            users.put(Integer.toString(id), m == null ? null : new UserInfo(m.name(), m.email()));
        }
        c.json(200, GoJson.h("schedule", GoJson.h("id", schedule.id(), "name", schedule.name(), "timezone",
                schedule.timezone(), "teamId", schedule.teamId()), "from", from, "to", to, "layers", layers, "final", shifts,
                "users", users));
    }

    private static Instant queryTime(Ctx c, String name) {
        try {
            return GoJson.parseTime(c.query(name)).toInstant();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    void createOverride(Ctx c) {
        OncallSchedule schedule = load(c);
        OverrideRequest request = schedule == null ? null : Bodies.bind(c, OverrideRequest.class, "Invalid request body");
        if (request == null) {
            return;
        }
        Handle tx = Db.tx(c);
        String problem = null;
        if (!request.startAt.isBefore(request.endAt)) {
            problem = "The override must end after it starts.";
        } else if (Duration.between(request.startAt, request.endAt).compareTo(MAX_OVERRIDE) > 0) {
            problem = "An override can last at most 30 days.";
        } else if (organizationRepository.getUserRole(tx, schedule.organizationId(), request.userId).isEmpty()) {
            problem = "The covering user must be a member of the organization.";
        }
        if (problem != null) {
            c.json(422, GoJson.error(problem));
            return;
        }
        Instant now = Instant.now();
        int userId = AuthContext.userId(c);
        int id = scheduleRepository.createOverride(tx, new OncallOverride(0, schedule.id(), request.userId,
                request.startAt, request.endAt, userId, now));
        c.json(201, new OncallOverride(id, schedule.id(), request.userId, request.startAt, request.endAt, userId, now));
    }

    void deleteOverride(Ctx c) {
        OncallSchedule schedule = load(c);
        if (schedule == null) {
            return;
        }
        Integer id = GoFormat.atoi(c.param("overrideId"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid override ID"));
            return;
        }
        Handle tx = Db.tx(c);
        OncallOverride override = scheduleRepository.findOverride(tx, id)
                .filter(o -> o.scheduleId() == schedule.id()).orElse(null);
        if (override == null) {
            c.json(404, GoJson.error("Override not found"));
            return;
        }
        int userId = AuthContext.userId(c);
        String role = AuthContext.userOrgRole(c);
        if (!"owner".equals(role) && !"admin".equals(role) && !Objects.equals(override.createdBy(), userId)
                && override.userId() != userId) {
            c.json(403, GoJson.error("Only the creator, the covering user, or an admin can delete an override"));
            return;
        }
        scheduleRepository.deleteOverride(tx, id);
        c.json(200, GoJson.h("message", "Override deleted"));
    }

    /** Per team and schedule, who is on call and who is next. */
    void now(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        Instant now = Instant.now();
        List<TeamWithCounts> teams = teamRepository.listByOrganization(tx, organizationId);
        Map<Integer, List<OncallSchedule>> schedules = scheduleRepository.listByOrganization(tx, organizationId).stream()
                .collect(Collectors.groupingBy(OncallSchedule::teamId));
        Map<Integer, OrganizationMember> members = oncallService.members(tx, organizationId);
        Map<Integer, List<OncallOverride>> overrides = scheduleRepository
                .overridesOfOrganization(tx, organizationId, now, now.plus(LOOKAHEAD)).stream()
                .collect(Collectors.groupingBy(OncallOverride::scheduleId));
        List<TeamNow> response = new ArrayList<>();
        for (TeamWithCounts team : teams) {
            List<ScheduleNow> entries = new ArrayList<>();
            for (OncallSchedule s : schedules.getOrDefault(team.id(), List.of())) {
                try {
                    entries.add(now(s, overrides.getOrDefault(s.id(), List.of()), members, now));
                } catch (InvalidException e) {
                    Log.error("stored definition of schedule " + s.id() + " failed to parse", e);
                }
            }
            response.add(new TeamNow(team, entries));
        }
        c.json(200, GoJson.h("teams", response));
    }

    private static ScheduleNow now(OncallSchedule s, List<OncallOverride> overrides, Map<Integer, OrganizationMember> members,
                                   Instant now) throws InvalidException {
        ScheduleDefinition def = Definitions.schedule(s.definition());
        ScheduleResolver.CurrentAndNext shifts = ScheduleResolver.currentAndNext(def, OncallService.zone(s), overrides, now);
        Shift current = shifts.current();
        OncallUser onCall = current == null ? null : user(members.get(current.userId()));
        OncallUser next = shifts.next() == null ? null : user(members.get(shifts.next().userId()));
        return new ScheduleNow(s.id(), s.name(), onCall == null ? List.of() : List.of(onCall),
                current == null ? null : current.end(), next, next == null ? null : shifts.next().start());
    }

    private static OncallUser user(OrganizationMember m) {
        return m == null ? null : new OncallUser(m.id(), m.name(), m.email());
    }

    /** The team that owns the project and who is on call for it. */
    void current(Ctx c) {
        var result = oncallService.onCallForProject(Db.tx(c), AuthContext.projectId(c), Instant.now());
        c.json(200, result.<Object>map(r -> r)
                .orElseGet(() -> GoJson.h("team", null, "schedules", List.of(), "oncall", List.of())));
    }

    private OncallSchedule load(Ctx c) {
        Integer id = GoFormat.atoi(c.param("scheduleId"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid schedule ID"));
            return null;
        }
        OncallSchedule schedule = scheduleRepository.findById(Db.tx(c), id)
                .filter(s -> s.organizationId() == AuthContext.organizationId(c)).orElse(null);
        if (schedule == null) {
            c.json(404, GoJson.error("Schedule not found"));
        }
        return schedule;
    }
}
