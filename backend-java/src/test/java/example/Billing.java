package example;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.services.accounts.PlanLimits;
import com.tracewayapp.traceway.services.accounts.RegistrationListener;
import com.tracewayapp.traceway.services.ingest.IngestPermission;
import com.tracewayapp.traceway.services.ingest.IngestPlan;
import com.tracewayapp.traceway.services.ingest.ReportEvent;
import com.tracewayapp.traceway.services.ingest.ReportListener;
import com.tracewayapp.traceway.services.notifications.AlertListener;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Two of everything per customer, and a memory of what happened. */
@Service
class Billing implements PlanLimits, IngestPlan, RegistrationListener, ReportListener, AlertListener {
    private static final int PLAN = 2;

    private final JdbcClient jdbc;
    private final List<String> created = new CopyOnWriteArrayList<>();
    private final List<String> cookies = new CopyOnWriteArrayList<>();
    private final List<Alert> alerts = new CopyOnWriteArrayList<>();
    private final Map<UUID, Usage> usage = new ConcurrentHashMap<>();
    private volatile Plan plan = new Plan(true, true, true, false);

    /** What a test sets: which uploads the plan covers, and whether the billing provider is down. */
    record Plan(boolean exceptions, boolean data, boolean replay, boolean failing) {}

    record Usage(int endpoints, int errors, int tasks, int recordings, int telemetryBytes, int recordingBytes) {
        private static Usage of(ReportEvent event) {
            return new Usage(event.endpointCount(), event.errorCount(), event.taskCount(), event.recordingCount(),
                    event.telemetryBytes(), event.recordingBytes());
        }

        private Usage plus(Usage other) {
            return new Usage(endpoints + other.endpoints, errors + other.errors, tasks + other.tasks, recordings + other.recordings,
                    telemetryBytes + other.telemetryBytes, recordingBytes + other.recordingBytes);
        }
    }

    Billing(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void checkProjects(int organizationId) {
        limit("projects", "SELECT COUNT(*) FROM projects WHERE organization_id = :id", organizationId);
    }

    @Override
    public void checkMembers(int organizationId) {
        limit("members", """
                SELECT (SELECT COUNT(*) FROM organization_users WHERE organization_id = :id)
                     + (SELECT COUNT(*) FROM invitations WHERE organization_id = :id AND status = 'pending')""", organizationId);
    }

    @Override
    public void checkMonitors(int organizationId) {
        limit("monitors", """
                SELECT COUNT(*) FROM synthetic_checks c JOIN projects p ON p.id = c.project_id
                WHERE p.organization_id = :id""", organizationId);
    }

    @Override
    public void checkOrganizations(int userId) {
        limit("organizations", "SELECT COUNT(*) FROM organization_users WHERE user_id = :id AND role = 'owner'", userId);
    }

    private void limit(String what, String count, int id) {
        if (jdbc.sql(count).param("id", id).query(Integer.class).single() >= PLAN) {
            throw ApiException.invalid("Your plan includes " + PLAN + " " + what + ".");
        }
    }

    @Override
    public IngestPermission permission(int organizationId) {
        return new IngestPermission(plan.exceptions(), plan.data(), plan.replay());
    }

    /** The bootstrap file creates organizations without a request. */
    @Override
    public void registered(Organization organization, User owner) {
        if (plan.failing()) {
            throw new IllegalStateException("the billing provider is down");
        }
        jdbc.sql("INSERT INTO example_ext_notes (note) VALUES (:note)").param("note", "org:" + organization.id()).update();
        created.add(organization.name() + " by " + owner.email());
        cookies.add(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes current
                ? Objects.requireNonNullElse(current.getRequest().getHeader(HttpHeaders.COOKIE), "") : "");
    }

    @Override
    public void stored(ReportEvent event) {
        usage.merge(event.projectId(), Usage.of(event), Usage::plus);
    }

    @Override
    public void fired(Alert alert) {
        if ((alert.subject() + alert.body()).contains("Hook")) {
            jdbc.sql("INSERT INTO example_ext_notes (note) VALUES ('failure')").update();
            if ((alert.subject() + alert.body()).contains("HookPanic")) {
                throw new IllegalStateException("the alert listener failed");
            }
            jdbc.sql("INSERT INTO no_such_table VALUES (1)").update();
        }
        alerts.add(alert);
    }

    void change(Plan plan) {
        this.plan = plan;
    }

    void leftTheStream() {
        cookies.add("left the stream");
    }

    int notes() {
        return jdbc.sql("SELECT COUNT(*) FROM example_ext_notes").query(Integer.class).single();
    }

    List<String> created() {
        return created;
    }

    List<String> cookies() {
        return cookies;
    }

    List<Alert> alerts() {
        return alerts;
    }

    Map<UUID, Usage> usage() {
        return usage;
    }
}
