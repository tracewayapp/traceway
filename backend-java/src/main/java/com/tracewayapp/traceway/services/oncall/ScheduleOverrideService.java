package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.dto.oncall.OverrideRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.oncall.OncallOverride;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ScheduleRepository;
import com.tracewayapp.traceway.util.TextFormat;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Standing in for each other on a schedule, which every member may arrange. */
@Service
public class ScheduleOverrideService {
    private static final Duration MAX_LENGTH = Duration.ofDays(30);
    private static final Set<String> ADMINS = Set.of("owner", "admin");

    private final ScheduleRepository scheduleRepository;
    private final OrganizationRepository organizationRepository;
    private final ScheduleService scheduleService;

    ScheduleOverrideService(ScheduleRepository scheduleRepository, OrganizationRepository organizationRepository,
            ScheduleService scheduleService) {
        this.scheduleRepository = scheduleRepository;
        this.organizationRepository = organizationRepository;
        this.scheduleService = scheduleService;
    }

    /** @param body read once the schedule is found */
    @Transactional
    public OncallOverride create(int organizationId, int scheduleId, int userId, Supplier<OverrideRequest> body) {
        scheduleService.get(organizationId, scheduleId);
        OverrideRequest request = body.get();
        if (!request.startAt().isBefore(request.endAt())) {
            throw ApiException.invalid("The override must end after it starts.");
        }
        if (Duration.between(request.startAt(), request.endAt()).compareTo(MAX_LENGTH) > 0) {
            throw ApiException.invalid("An override can last at most 30 days.");
        }
        if (organizationRepository.getUserRole(organizationId, request.userId()).isEmpty()) {
            throw ApiException.invalid("The covering user must be a member of the organization.");
        }
        OncallOverride override = new OncallOverride(0, scheduleId, request.userId(), request.startAt(), request.endAt(), userId,
                Instant.now());
        return override.withId(scheduleRepository.createOverride(override));
    }

    /** @param overrideId as in the path, looked at once the schedule is found */
    @Transactional
    public void delete(int organizationId, int scheduleId, String overrideId, int userId) {
        scheduleService.get(organizationId, scheduleId);
        Integer id = TextFormat.atoi(overrideId);
        if (id == null) {
            throw ApiException.badRequest("Invalid override ID");
        }
        OncallOverride override = scheduleRepository.findOverride(id).filter(found -> found.scheduleId() == scheduleId)
                .orElseThrow(() -> ApiException.notFound("Override not found"));
        if (override.userId() != userId && !Objects.equals(override.createdBy(), userId)
                && !ADMINS.contains(organizationRepository.getUserRole(organizationId, userId))) {
            throw ApiException.forbidden("Only the creator, the covering user, or an admin can delete an override");
        }
        scheduleRepository.deleteOverride(id);
    }
}
