package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.dto.oncall.OverrideResponse;
import com.tracewayapp.traceway.dto.oncall.ScheduleDetailResponse;
import com.tracewayapp.traceway.dto.oncall.ScheduleRequest;
import com.tracewayapp.traceway.dto.oncall.ScheduleResponse;
import com.tracewayapp.traceway.dto.oncall.ScheduleTimelineResponse;
import com.tracewayapp.traceway.dto.oncall.ScheduleTimelineResponse.LayerShifts;
import com.tracewayapp.traceway.dto.oncall.ScheduleTimelineResponse.Subject;
import com.tracewayapp.traceway.dto.oncall.ShiftResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.models.accounts.OrganizationMember;
import com.tracewayapp.traceway.models.oncall.Layer;
import com.tracewayapp.traceway.models.oncall.OncallOverride;
import com.tracewayapp.traceway.models.oncall.OncallSchedule;
import com.tracewayapp.traceway.models.oncall.ScheduleDefinition;
import com.tracewayapp.traceway.models.oncall.Shift;
import com.tracewayapp.traceway.models.oncall.StepTarget;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ScheduleRepository;
import com.tracewayapp.traceway.repositories.transactional.TeamRepository;
import com.tracewayapp.traceway.util.TimeZones;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** What admins do with the on-call schedules of an organization, and how a schedule looks over time. */
@Service
public class ScheduleService {
    private static final Duration SHOWN_OVERRIDES = Duration.ofDays(30);
    private static final Duration MAX_TIMELINE = Duration.ofDays(62);
    private static final String DEFAULT_TIMEZONE = "UTC";

    private final ScheduleRepository scheduleRepository;
    private final TeamRepository teamRepository;
    private final OrganizationRepository organizationRepository;
    private final Definitions definitions;
    private final OncallService oncallService;

    ScheduleService(ScheduleRepository scheduleRepository, TeamRepository teamRepository,
            OrganizationRepository organizationRepository, Definitions definitions, OncallService oncallService) {
        this.scheduleRepository = scheduleRepository;
        this.teamRepository = teamRepository;
        this.organizationRepository = organizationRepository;
        this.definitions = definitions;
        this.oncallService = oncallService;
    }

    public List<OncallSchedule> list(int organizationId) {
        return scheduleRepository.listByOrganization(organizationId);
    }

    public ScheduleDetailResponse detail(int organizationId, int id) {
        OncallSchedule schedule = get(organizationId, id);
        Instant now = Instant.now();
        return new ScheduleDetailResponse(scheduleRepository.overrides(id, now, now.plus(SHOWN_OVERRIDES)).stream()
                .map(OverrideResponse::of).toList(), ScheduleResponse.of(schedule));
    }

    OncallSchedule get(int organizationId, int id) {
        return scheduleRepository.findById(id).filter(schedule -> schedule.organizationId() == organizationId)
                .orElseThrow(() -> ApiException.notFound("Schedule not found"));
    }

    @Transactional
    public OncallSchedule create(int organizationId, int userId, ScheduleRequest request) {
        requireTeamAndFreeName(organizationId, 0, request);
        String timezone = timezone(organizationId, request.timezone());
        OncallSchedule schedule = OncallSchedule.created(organizationId, request.teamId(), request.name(), request.description(),
                timezone, definition(organizationId, request.definition()), userId);
        return schedule.withId(scheduleRepository.create(schedule));
    }

    /** @param body read once the schedule is found */
    @Transactional
    public OncallSchedule update(int organizationId, int id, Supplier<ScheduleRequest> body) {
        OncallSchedule schedule = get(organizationId, id);
        ScheduleRequest request = body.get();
        requireTeamAndFreeName(organizationId, id, request);
        String timezone = timezone(organizationId, request.timezone());
        OncallSchedule edited = schedule.edited(request.teamId(), request.name(), request.description(), timezone,
                definition(organizationId, request.definition()));
        scheduleRepository.update(edited);
        return edited;
    }

    /** Refused while an escalation policy pages the schedule. */
    @Transactional
    public void delete(int organizationId, int id) {
        get(organizationId, id);
        List<String> policies = definitions.policiesReferencing(organizationId, StepTarget.SCHEDULE, Set.of(id));
        if (!policies.isEmpty()) {
            throw ApiException.invalid("This schedule is used by escalation policy(ies): " + String.join(", ", policies)
                    + ". Remove those steps first.");
        }
        scheduleRepository.delete(id);
    }

    private void requireTeamAndFreeName(int organizationId, int scheduleId, ScheduleRequest request) {
        if (teamRepository.findById(request.teamId()).filter(team -> team.organizationId() == organizationId).isEmpty()) {
            throw ApiException.invalid("The schedule must belong to a team in this organization.");
        }
        if (scheduleRepository.findByName(organizationId, request.name()).filter(schedule -> schedule.id() != scheduleId)
                .isPresent()) {
            throw ApiException.invalid("A schedule with this name already exists.");
        }
    }

    private String timezone(int organizationId, String wanted) {
        String timezone = !wanted.isEmpty() ? wanted : organizationRepository.findById(organizationId).map(Organization::timezone)
                .filter(zone -> !zone.isEmpty()).orElse(DEFAULT_TIMEZONE);
        String problem = TimeZones.timezoneProblem(timezone);
        if (problem != null) {
            throw ApiException.invalid(problem);
        }
        return timezone;
    }

    /** The definition to store, once it is found usable. */
    private RawJson definition(int organizationId, RawJson wanted) {
        ScheduleDefinition definition;
        try {
            definition = Definitions.schedule(wanted);
        } catch (InvalidException e) {
            throw ApiException.invalid(e.getMessage());
        }
        Set<Integer> members = oncallService.members(organizationId).keySet();
        for (Layer layer : definition.layers()) {
            if (!members.containsAll(layer.userIds())) {
                throw ApiException.invalid("Layer \"" + layer.name()
                        + "\" includes someone who is not a member of the organization.");
            }
        }
        return RawJson.of(definition);
    }

    /** Renders the schedule over {@code [from, to)}, which are RFC 3339 and looked at once the schedule is found. */
    public ScheduleTimelineResponse timeline(int organizationId, int id, String from, String to) {
        OncallSchedule schedule = get(organizationId, id);
        Instant start = time("from", from);
        Instant end = time("to", to);
        if (!start.isBefore(end)) {
            throw ApiException.badRequest("from must be before to");
        }
        if (Duration.between(start, end).compareTo(MAX_TIMELINE) > 0) {
            throw ApiException.badRequest("The timeline range can span at most 62 days");
        }
        return timeline(schedule, start, end);
    }

    private static Instant time(String parameter, String text) {
        try {
            return Json.parseTime(text).toInstant();
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("Invalid or missing " + parameter + " parameter");
        }
    }

    private ScheduleTimelineResponse timeline(OncallSchedule schedule, Instant from, Instant to) {
        ScheduleDefinition definition;
        try {
            definition = Definitions.schedule(schedule.definition());
        } catch (InvalidException e) {
            throw new IllegalStateException("stored definition of schedule " + schedule.id() + " failed to parse", e);
        }
        ZoneId zone = OncallService.zone(schedule);
        List<LayerShifts> layers = definition.layers().stream().map(layer -> new LayerShifts(layer.id(), layer.name(),
                ShiftResponse.of(ScheduleResolver.layer(layer, zone, from, to)))).toList();
        List<OncallOverride> overrides = scheduleRepository.overrides(schedule.id(), from, to);
        List<Shift> shifts = ScheduleResolver.range(definition, zone, overrides, from, to);
        Set<Integer> userIds = shifts.stream().map(Shift::userId).collect(Collectors.toCollection(TreeSet::new));
        layers.forEach(layer -> layer.shifts().forEach(shift -> userIds.add(shift.userId())));
        return new ScheduleTimelineResponse(ShiftResponse.of(shifts), from, layers, Subject.of(schedule), to,
                users(schedule.organizationId(), userIds));
    }

    private Map<String, ScheduleTimelineResponse.User> users(int organizationId, Set<Integer> userIds) {
        Map<Integer, OrganizationMember> members = oncallService.members(organizationId);
        Map<String, ScheduleTimelineResponse.User> users = new TreeMap<>();
        for (int userId : userIds) {
            OrganizationMember member = members.get(userId);
            users.put(Integer.toString(userId),
                    member == null ? null : new ScheduleTimelineResponse.User(member.name(), member.email()));
        }
        return users;
    }
}
