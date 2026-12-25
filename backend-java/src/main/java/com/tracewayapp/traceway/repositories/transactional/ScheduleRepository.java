package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.oncall.OncallOverride;
import com.tracewayapp.traceway.models.oncall.OncallSchedule;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** On-call schedules and their overrides. */
@Repository
public class ScheduleRepository {
    private static final String SELECT = "SELECT id, organization_id, team_id, name, description, timezone, definition,"
            + " created_by, created_at, updated_at FROM oncall_schedules ";
    private static final String OVERRIDES = "SELECT id, schedule_id, user_id, start_at, end_at, created_by, created_at"
            + " FROM oncall_overrides ";

    private final JdbcClient jdbc;

    ScheduleRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<OncallSchedule> findById(int id) {
        return jdbc.sql(SELECT + "WHERE id = :id").param("id", id).query(OncallSchedule.class).optional();
    }

    public Optional<OncallSchedule> findByName(int organizationId, String name) {
        return jdbc.sql(SELECT + "WHERE organization_id = :org AND LOWER(name) = LOWER(:name)")
                .param("org", organizationId).param("name", name).query(OncallSchedule.class).optional();
    }

    public List<OncallSchedule> listByOrganization(int organizationId) {
        return jdbc.sql(SELECT + "WHERE organization_id = :org ORDER BY name ASC, id ASC").param("org", organizationId)
                .query(OncallSchedule.class).list();
    }

    public List<OncallSchedule> listByTeam(int teamId) {
        return jdbc.sql(SELECT + "WHERE team_id = :team_id ORDER BY created_at ASC, id ASC").param("team_id", teamId)
                .query(OncallSchedule.class).list();
    }

    public int create(OncallSchedule schedule) {
        return Rows.insert(jdbc, "oncall_schedules", schedule);
    }

    public void update(OncallSchedule schedule) {
        Rows.update(jdbc, "oncall_schedules", schedule);
    }

    public void delete(int id) {
        jdbc.sql("DELETE FROM oncall_schedules WHERE id = :id").param("id", id).update();
    }

    public Optional<OncallOverride> findOverride(int id) {
        return jdbc.sql(OVERRIDES + "WHERE id = :id").param("id", id).query(OncallOverride.class).optional();
    }

    /** Overrides that touch {@code [from, to)}, oldest first. */
    public List<OncallOverride> overrides(int scheduleId, Instant from, Instant to) {
        return jdbc.sql(OVERRIDES + "WHERE schedule_id = :id AND end_at > :from AND start_at < :to"
                + " ORDER BY created_at ASC, id ASC").param("id", scheduleId).param("from", from).param("to", to)
                .query(OncallOverride.class).list();
    }

    /** The same for every schedule of the organization. */
    public List<OncallOverride> overridesOfOrganization(int organizationId, Instant from, Instant to) {
        return jdbc.sql(OVERRIDES + "WHERE schedule_id IN (SELECT id FROM oncall_schedules WHERE organization_id = :org)"
                        + " AND end_at > :from AND start_at < :to ORDER BY created_at ASC, id ASC")
                .param("org", organizationId).param("from", from).param("to", to).query(OncallOverride.class).list();
    }

    public int createOverride(OncallOverride override) {
        return Rows.insert(jdbc, "oncall_overrides", override);
    }

    public void deleteOverride(int id) {
        jdbc.sql("DELETE FROM oncall_overrides WHERE id = :id").param("id", id).update();
    }

    /** A removed member's overrides in every schedule of the organization. */
    public void deleteOverridesOfUser(int organizationId, int userId) {
        jdbc.sql("DELETE FROM oncall_overrides WHERE user_id = :user_id AND schedule_id IN"
                + " (SELECT id FROM oncall_schedules WHERE organization_id = :org)").param("user_id", userId)
                .param("org", organizationId).update();
    }
}
