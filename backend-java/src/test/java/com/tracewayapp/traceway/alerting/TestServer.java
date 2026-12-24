package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationChannel;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.oncall.OncallModule;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.projects.ProjectsModule;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** Migrated databases of an embedded store with an organization of two members and one project, without the workers running. */
public final class TestServer {
    static final List<TestServer> OPEN = new ArrayList<>();

    public final Parts parts;
    public final Db db;
    public final int organization;
    public final int alice;
    public final int bob;
    public final UUID project;

    public TestServer(Path directory, Map<String, String> settings) throws Exception {
        this(Storage.SQLITE, directory, settings);
    }

    public TestServer(Storage storage, Path directory, Map<String, String> settings) throws Exception {
        this(storage, directory, settings, _ -> { });
    }

    /** @param fakes puts parts of the test in place of the server's */
    TestServer(Storage storage, Path directory, Map<String, String> settings, Consumer<Parts> fakes) throws Exception {
        Config config = new Config(storage, name -> switch (name) {
            case "SQLITE_PATH" -> directory.resolve("traceway.db").toString();
            case "JWT_SECRET" -> "a signing key of tests, long enough to use";
            default -> settings.getOrDefault(name, "");
        });
        db = Db.open(config);
        OPEN.add(this);
        db.migrate();
        parts = Parts.of(config, db);
        fakes.accept(parts);
        App app = parts.get(App.class);
        for (Class<? extends com.tracewayapp.traceway.app.Module> module : List.of(ProjectsModule.class, AlertingModule.class, OncallModule.class)) {
            parts.get(module).init(app);
        }
        organization = db.transaction(tx -> parts.get(OrganizationRepository.class).create(tx, "Acme", "UTC").id());
        alice = user("alice@example.com", "Alice");
        bob = user("bob@example.com", "Bob");
        project = db.transaction(tx -> parts.get(ProjectRepository.class).createWithOrganization(tx, "HS API", "gin", organization).id());
    }

    /** Before the temporary directory goes: an open database puts files back while it is being deleted. */
    void close() throws IOException {
        db.main().close();
        if (db.duckDb() == null) {
            db.telemetry().close();
        } else {
            db.duckDb().close();
        }
    }

    private int user(String email, String name) {
        return db.transaction(tx -> {
            int id = parts.get(UserRepository.class).create(tx, email, name, "x").id();
            parts.get(OrganizationRepository.class).addUser(tx, organization, id, "user");
            return id;
        });
    }

    int channel(String type, String config) {
        Instant now = Instant.now();
        return db.transaction(tx -> parts.get(NotificationChannelRepository.class).create(tx,
                new NotificationChannel(0, project, "Ops", type, new RawJson(config), true, null, now, now)));
    }

    NotificationRule rule(int channel, String type, int cooldown, String config) {
        Instant now = Instant.now();
        NotificationRule rule = db.transaction(tx -> {
            int id = parts.get(NotificationRuleRepository.class).create(tx, new NotificationRule(0, project, channel, "freshness", type,
                    new RawJson(config), true, cooldown, "", null, null, now, now));
            return parts.get(NotificationRuleRepository.class).findById(tx, id).orElseThrow();
        });
        parts.get(Cooldowns.class).clearRule(rule.id());
        return rule;
    }

    EvalResult evaluate(NotificationRule rule, UUID project) throws Exception {
        return parts.get(PolledRules.class).types.get(rule.ruleType()).evaluate(rule, project);
    }

    /** The queued messages, oldest first; they are removed so that the next call reads only what came after. */
    List<NotificationMessage> takeQueued() throws Exception {
        return db.transaction(tx -> {
            List<String> messages = tx.createQuery("SELECT message FROM notification_outbox ORDER BY id").mapTo(String.class).list();
            tx.execute("DELETE FROM notification_outbox");
            List<NotificationMessage> out = new ArrayList<>();
            for (String m : messages) {
                out.add(GoJson.decode(m.getBytes(StandardCharsets.UTF_8), NotificationMessage.class));
            }
            return out;
        });
    }
}
