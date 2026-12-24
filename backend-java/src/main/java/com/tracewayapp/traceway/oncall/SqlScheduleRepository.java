package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.oncall.OncallModels.OncallOverride;
import com.tracewayapp.traceway.oncall.OncallModels.OncallSchedule;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

/** On-call schedules and their overrides, on SQLite and PostgreSQL. */
@Singleton
final class SqlScheduleRepository implements ScheduleRepository {
    private static final String SELECT = "SELECT id, organization_id, team_id, name, description, timezone, definition,"
            + " created_by, created_at, updated_at FROM oncall_schedules ";
    private static final String OVERRIDES = "SELECT id, schedule_id, user_id, start_at, end_at, created_by, created_at"
            + " FROM oncall_overrides ";

    @Inject
    SqlScheduleRepository() {
}

    @Override
    public Optional<OncallSchedule> findById(Handle tx, int id) {
        return tx.createQuery(SELECT + "WHERE id = :id").bind("id", id).mapTo(OncallSchedule.class).findFirst();
    }

    @Override
    public Optional<OncallSchedule> findByName(Handle tx, int organizationId, String name) {
        return tx.createQuery(SELECT + "WHERE organization_id = :org AND LOWER(name) = LOWER(:name)")
                .bind("org", organizationId).bind("name", name).mapTo(OncallSchedule.class).findFirst();
    }

    @Override
    public List<OncallSchedule> listByOrganization(Handle tx, int organizationId) {
        return tx.createQuery(SELECT + "WHERE organization_id = :org ORDER BY name ASC, id ASC").bind("org", organizationId)
                .mapTo(OncallSchedule.class).list();
    }

    @Override
    public List<OncallSchedule> listByTeam(Handle tx, int teamId) {
        return tx.createQuery(SELECT + "WHERE team_id = :team_id ORDER BY created_at ASC, id ASC").bind("team_id", teamId)
                .mapTo(OncallSchedule.class).list();
    }

    @Override
    public int create(Handle tx, OncallSchedule schedule) {
        return Rows.insert(tx, "oncall_schedules", schedule);
    }

    @Override
    public void update(Handle tx, OncallSchedule schedule) {
        Rows.update(tx, "oncall_schedules", schedule);
    }

    @Override
    public void delete(Handle tx, int id) {
        tx.createUpdate("DELETE FROM oncall_schedules WHERE id = :id").bind("id", id).execute();
    }

    @Override
    public Optional<OncallOverride> findOverride(Handle tx, int id) {
        return tx.createQuery(OVERRIDES + "WHERE id = :id").bind("id", id).mapTo(OncallOverride.class).findFirst();
    }

    /** Overrides that touch {@code [from, to)}, oldest first. */
    @Override
    public List<OncallOverride> overrides(Handle tx, int scheduleId, Instant from, Instant to) {
        return tx.createQuery(OVERRIDES + "WHERE schedule_id = :id AND end_at > :from AND start_at < :to"
                + " ORDER BY created_at ASC, id ASC").bind("id", scheduleId).bind("from", from).bind("to", to)
                .mapTo(OncallOverride.class).list();
    }

    /** The same for every schedule of the organization. */
    @Override
    public List<OncallOverride> overridesOfOrganization(Handle tx, int organizationId, Instant from, Instant to) {
        return tx.createQuery(OVERRIDES + "WHERE schedule_id IN (SELECT id FROM oncall_schedules WHERE organization_id = :org)"
                        + " AND end_at > :from AND start_at < :to ORDER BY created_at ASC, id ASC")
                .bind("org", organizationId).bind("from", from).bind("to", to).mapTo(OncallOverride.class).list();
    }

    @Override
    public int createOverride(Handle tx, OncallOverride override) {
        return Rows.insert(tx, "oncall_overrides", override);
    }

    @Override
    public void deleteOverride(Handle tx, int id) {
        tx.createUpdate("DELETE FROM oncall_overrides WHERE id = :id").bind("id", id).execute();
    }

    /** A removed member's overrides in every schedule of the organization. */
    @Override
    public void deleteOverridesOfUser(Handle tx, int organizationId, int userId) {
        tx.createUpdate("DELETE FROM oncall_overrides WHERE user_id = :user_id AND schedule_id IN"
                + " (SELECT id FROM oncall_schedules WHERE organization_id = :org)").bind("user_id", userId)
                .bind("org", organizationId).execute();
    }
}
