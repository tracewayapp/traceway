package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.accounts.AccountsModule;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationChannel;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.email.EmailService;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.oncall.OncallModule;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.projects.ProjectsModule;
import com.tracewayapp.traceway.telemetry.read.EmbeddedDialect;
import com.tracewayapp.traceway.telemetry.read.EmbeddedHistogramReads;
import com.tracewayapp.traceway.telemetry.read.HistogramReads;
import com.tracewayapp.traceway.telemetry.store.EmbeddedRepositories;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Migrated databases of an embedded store with an organization of two members and one project, without the workers running. */
public final class TestServer {
    public final int organization;
    public final int alice;
    public final int bob;
    public final UUID project;

    public TestServer(Path directory, Map<String, String> settings) throws Exception {
        this(Storage.SQLITE, directory, settings);
    }

    public TestServer(Storage storage, Path directory, Map<String, String> settings) throws Exception {
        Config config = new Config(storage, name -> name.equals("SQLITE_PATH") ? directory.resolve("traceway.db").toString()
                : settings.getOrDefault(name, ""));
        Db.init(config);
        Db.migrate();
        EmbeddedRepositories.register(storage);
        Repositories.register(HistogramReads.class, new EmbeddedHistogramReads(EmbeddedDialect.of(storage)));
        App app = new App(config, new Router());
        new AccountsModule().init(app);
        new ProjectsModule().init(app);
        new AlertingModule().init(app);
        new OncallModule().init(app);
        EmailService.init(config);
        organization = Db.transaction(tx -> OrganizationRepository.get().create(tx, "Acme", "UTC").id());
        alice = user("alice@example.com", "Alice");
        bob = user("bob@example.com", "Bob");
        project = Db.transaction(tx -> ProjectRepository.get().createWithOrganization(tx, "HS API", "gin", organization).id());
    }

    /** Before the temporary directory goes: an open database puts files back while it is being deleted. */
    public static void close() throws Exception {
        Db.main().close();
        Db.telemetry().close();
    }

    private int user(String email, String name) {
        return Db.transaction(tx -> {
            int id = UserRepository.get().create(tx, email, name, "x").id();
            OrganizationRepository.get().addUser(tx, organization, id, "user");
            return id;
        });
    }

    int channel(String type, String config) {
        Instant now = Instant.now();
        return Db.transaction(tx -> NotificationChannelRepository.get().create(tx,
                new NotificationChannel(0, project, "Ops", type, new RawJson(config), true, null, now, now)));
    }

    NotificationRule rule(int channel, String type, int cooldown, String config) {
        Instant now = Instant.now();
        NotificationRule rule = Db.transaction(tx -> {
            int id = NotificationRuleRepository.get().create(tx, new NotificationRule(0, project, channel, "freshness", type,
                    new RawJson(config), true, cooldown, "", null, null, now, now));
            return NotificationRuleRepository.get().findById(tx, id).orElseThrow();
        });
        Cooldowns.clearRule(rule.id());
        return rule;
    }

    static EvalResult evaluate(NotificationRule rule, UUID project) throws Exception {
        return PolledRules.TYPES.get(rule.ruleType()).evaluate(rule, project);
    }

    /** The queued messages, oldest first; they are removed so that the next call reads only what came after. */
    static List<NotificationMessage> takeQueued() throws Exception {
        return Db.transaction(tx -> {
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
