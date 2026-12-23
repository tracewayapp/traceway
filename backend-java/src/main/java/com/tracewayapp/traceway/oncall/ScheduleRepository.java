package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.oncall.OncallModels.OncallOverride;
import com.tracewayapp.traceway.oncall.OncallModels.OncallSchedule;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

public interface ScheduleRepository {
    static ScheduleRepository get() {
        return Repositories.get(ScheduleRepository.class);
    }

    Optional<OncallSchedule> findById(Handle tx, int id);

    Optional<OncallSchedule> findByName(Handle tx, int organizationId, String name);

    List<OncallSchedule> listByOrganization(Handle tx, int organizationId);

    List<OncallSchedule> listByTeam(Handle tx, int teamId);

    int create(Handle tx, OncallSchedule schedule);

    void update(Handle tx, OncallSchedule schedule);

    void delete(Handle tx, int id);

    Optional<OncallOverride> findOverride(Handle tx, int id);

    /** Overrides that touch {@code [from, to)}, oldest first. */
    List<OncallOverride> overrides(Handle tx, int scheduleId, Instant from, Instant to);

    /** The same for every schedule of the organization. */
    List<OncallOverride> overridesOfOrganization(Handle tx, int organizationId, Instant from, Instant to);

    int createOverride(Handle tx, OncallOverride override);

    void deleteOverride(Handle tx, int id);

    /** A removed member's overrides in every schedule of the organization. */
    void deleteOverridesOfUser(Handle tx, int organizationId, int userId);
}
