package example;

import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.alerting.AlertHooks.Alert;
import com.tracewayapp.traceway.app.ExtensionPoints;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.ext.Extension;
import com.tracewayapp.traceway.ext.Extensions;
import com.tracewayapp.traceway.ext.Limit;
import com.tracewayapp.traceway.ext.Traceway;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.ingest.IngestPermission;
import com.tracewayapp.traceway.ingest.ReportEvent;
import org.jdbi.v3.core.Handle;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * An application that sells plans: it starts the server with an extension that uses every hook.
 * {@code backend-rust/tests/extensions.py} runs it.
 */
public final class ExampleApplication implements Extension {
    private static final int PLAN = 2;

    private final List<String> created = new CopyOnWriteArrayList<>();
    private final List<String> cookies = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> alerts = new CopyOnWriteArrayList<>();
    private final Map<UUID, Usage> usage = new ConcurrentHashMap<>();
    private final HttpClient client = HttpClient.newHttpClient();
    private volatile IngestPermission permission = IngestPermission.ALL;
    private volatile boolean billingDown;
    private volatile Db db;

    /** What a test sets: which uploads the plan covers, and whether the billing provider answers. */
    public record Plan(boolean exceptions, boolean data, boolean replay, boolean failing) {}

    private record Usage(int endpoints, int errors, int tasks, int recordings, int telemetryBytes, int recordingBytes) {
        static Usage of(ReportEvent event) {
            return new Usage(event.endpointCount(), event.errorCount(), event.taskCount(), event.recordingCount(),
                    event.telemetryBytes(), event.recordingBytes());
        }

        Usage plus(Usage o) {
            return new Usage(endpoints + o.endpoints, errors + o.errors, tasks + o.tasks, recordings + o.recordings,
                    telemetryBytes + o.telemetryBytes, recordingBytes + o.recordingBytes);
        }

        Map<String, Object> json() {
            return Map.of("EndpointCount", endpoints, "ErrorCount", errors, "TaskCount", tasks, "RecordingCount", recordings,
                    "TelemetryBytes", telemetryBytes, "RecordingBytes", recordingBytes);
        }
    }

    public static void main(String[] args) throws Exception {
        Traceway.standalone(new ExampleApplication());
    }

    @Override
    public void extend(Extensions server) {
        server.projectLimit(counted("projects", "SELECT COUNT(*) FROM projects WHERE organization_id = :id"))
                .memberLimit(counted("members", """
                        SELECT (SELECT COUNT(*) FROM organization_users WHERE organization_id = :id)
                             + (SELECT COUNT(*) FROM invitations WHERE organization_id = :id AND status = 'pending')"""))
                .monitorLimit(counted("monitors", """
                        SELECT COUNT(*) FROM synthetic_checks c JOIN projects p ON p.id = c.project_id
                        WHERE p.organization_id = :id"""))
                .organizationLimit(counted("organizations",
                        "SELECT COUNT(*) FROM organization_users WHERE user_id = :id AND role = 'owner'"))
                .ingestPermission(_ -> permission)
                .onReport(event -> usage.merge(event.projectId(), Usage.of(event), Usage::plus))
                .onAlert((_, alert) -> alerts.add(json(alert)))
                .afterRegistration(this::registered)
                .afterRegistrationRequest((c, _, _, _) -> cookies.add(c.header("Cookie")))
                .postgresMigrations("schema_migrations_example", new TreeMap<>(Map.of("000001_create_example_ext",
                        "CREATE TABLE IF NOT EXISTS example_ext_notes (id BIGSERIAL PRIMARY KEY, note TEXT NOT NULL)")), false)
                .afterStartup(running -> createNotesOnSqlite(running.db()))
                .ingestSlotsPerCpu(12)
                .asyncInserts(256)
                .routes(this::routes);
    }

    private static Limit counted(String what, String count) {
        return (tx, id) -> {
            if (tx.createQuery(count).bind("id", id).mapTo(Integer.class).one() >= PLAN) {
                throw Limit.exceeded("Your plan includes " + PLAN + " " + what + ".");
            }
        };
    }

    private static void createNotesOnSqlite(Db db) {
        if (db.storage() != Storage.PGCH) {
            db.transaction(tx -> tx.execute(
                    "CREATE TABLE IF NOT EXISTS example_ext_notes (id INTEGER PRIMARY KEY, note TEXT NOT NULL)"));
        }
    }

    private void registered(Handle tx, Organization organization, User user) {
        if (billingDown) {
            throw new IllegalStateException("the billing provider is down");
        }
        tx.createUpdate("INSERT INTO example_ext_notes (note) VALUES (:note)").bind("note", "org:" + organization.id()).execute();
        created.add(organization.name() + " by " + user.email());
    }

    private static Map<String, Object> json(Alert alert) {
        return Map.of("ProjectID", alert.projectId(), "RuleID", alert.ruleId(), "DeliveryID", alert.deliveryId(),
                "RuleType", alert.ruleType(), "IssueHash", alert.issueHash(), "Subject", alert.subject(), "Body", alert.body());
    }

    private void routes(Router.Group api, ExtensionPoints server) {
        db = server.db();
        api.get("/example/state", this::state);
        api.put("/example/state", c -> {
            Plan plan = c.bindJson(Plan.class);
            permission = new IngestPermission(plan.exceptions(), plan.data(), plan.replay());
            billingDown = plan.failing();
            c.status(204);
        });
        api.get("/example/me", server.auth()::authenticate, c -> c.json(200,
                Map.of("user", AuthContext.userId(c), "email", c.<String>get(AuthContext.USER_EMAIL))));
        for (String method : List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")) {
            api.handle(method, "/example/echo/*rest", ExampleApplication::echo);
        }
        api.get("/example/core", this::core);
        api.get("/example/large", c -> c.string(200, "traceway ".repeat(100_000)));
        api.get("/example/stream", this::stream);
        api.get("/example/redirect", c -> c.redirect(302, "https://example.com/next?a=b"));
        api.get("/organizations/:organizationId/sre/status", server.auth()::authenticate, c -> c.json(200, Map.of(
                "organizationId", 1, "on", true, "state", "on", "slackChannel", "#" + c.param("organizationId"),
                "projects", List.of(), "working", List.of(), "pageUrl", "https://cloud.tracewayapp.com/sre")));
    }

    private void state(Ctx c) {
        int notes = db.transaction(tx -> tx.createQuery("SELECT COUNT(*) FROM example_ext_notes").mapTo(Integer.class).one());
        Map<String, Object> usageByProject = new HashMap<>();
        usage.forEach((project, used) -> usageByProject.put(project.toString(), used.json()));
        c.json(200, Map.of("created", created, "cookies", cookies, "alerts", alerts, "usage", usageByProject, "notes", notes));
    }

    private static void echo(Ctx c) throws IOException {
        Map<String, List<String>> headers = new HashMap<>();
        c.requestHeaders().forEach((name, values) -> headers.put(name.toLowerCase(Locale.ROOT), values));
        c.header("X-Example", "one");
        c.responseHeaders().add("Set-Cookie", "a=1");
        c.responseHeaders().add("Set-Cookie", "b=2");
        c.json(418, Map.of("method", c.method(), "uri", c.path() + "?" + c.rawQuery(), "host", c.host(), "ip", c.clientIP(),
                "headers", headers, "body", new String(c.body(), StandardCharsets.UTF_8)));
    }

    /** An extension may call the API it is part of. */
    private void core(Ctx c) throws Exception {
        HttpResponse<byte[]> answer = client.send(HttpRequest.newBuilder(URI.create("http://" + c.host() + "/api/projects"))
                .header("Authorization", c.header("Authorization")).build(), HttpResponse.BodyHandlers.ofByteArray());
        c.data(answer.statusCode(), "application/json", answer.body());
    }

    private void stream(Ctx c) throws Exception {
        c.header("Content-Type", "text/event-stream");
        c.disableIdleTimeout();
        try (OutputStream events = c.stream()) {
            for (int i = 0; ; i++) {
                events.write(("data: " + i + "\n\n").getBytes(StandardCharsets.UTF_8));
                events.flush();
                Thread.sleep(200);
            }
        } catch (IOException e) {
            cookies.add("left the stream");
        }
    }
}
