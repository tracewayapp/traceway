package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.http.Refusal;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.outbox.Drain;
import com.tracewayapp.traceway.outbox.Outbox;
import com.tracewayapp.traceway.outbox.OutboxRepository;
import com.tracewayapp.traceway.outbox.SqlOutboxRepository;
import com.tracewayapp.traceway.projects.ProjectHooks;
import com.tracewayapp.traceway.slo.SloController;
import com.tracewayapp.traceway.telemetry.read.EmbeddedDialect;
import com.tracewayapp.traceway.telemetry.store.RowWriter;

/**
 * The alerting domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
public final class AlertingModule implements Module {
    @Override
    public String name() {
        return "alerting";
    }

    private static volatile Config config;

    static Config config() {
        return config;
    }

    @Override
    public void init(App app) {
        config = app.config();
        Repositories.register(OutboxRepository.class, new SqlOutboxRepository());
        Repositories.register(NotificationChannelRepository.class, new SqlNotificationChannelRepository());
        Repositories.register(NotificationRuleRepository.class, new SqlNotificationRuleRepository());
        Repositories.register(NotificationRuleFiringRepository.class, new SqlNotificationRuleFiringRepository());
        Repositories.register(NotificationRuleStateRepository.class, new SqlNotificationRuleStateRepository());
        if (Db.storage() != Storage.PGCH) {
            Repositories.register(FiredNotificationRepository.class, new EmbeddedFiredNotificationRepository(RowWriter.of(Db.storage())));
            Repositories.register(AlertReads.class, new EmbeddedAlertReads(EmbeddedDialect.of(Db.storage())));
            Repositories.register(IssueArchive.class, new EmbeddedIssueArchive());
        } else {
            Repositories.register(FiredNotificationRepository.class, new ClickHouseFiredNotificationRepository());
            Repositories.register(AlertReads.class, new ClickHouseAlertReads());
            Repositories.register(IssueArchive.class, (projectId, hashes) -> ExceptionReads.get().archive(projectId, hashes));
        }
        ProjectHooks.addBeforeDelete(Outbox::cancelForProject);
        Drain.configure(Dispatch::send, Dispatch::onDelivered);
    }

    @Override
    public void start(App app) {
        Drain.start(Config.pollSeconds(config.outboxPollSeconds, 15));
        Evaluator.start(Config.pollSeconds(config.notificationPollSeconds, 60));
    }

    @Override
    public void stop(App app) {
        Evaluator.stop();
        Drain.stop();
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        if (app.config().emailPreviewEnabled.equals("true")) {
            api.get("/email-preview", EmailPreviewController::index);
            api.get("/email-preview/:template", EmailPreviewController::show);
        }
        api.get("/notification-channels", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, NotificationChannelController::list);
        api.post("/notification-channels", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, NotificationChannelController::create);
        api.put("/notification-channels/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, NotificationChannelController::update);
        api.delete("/notification-channels/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, NotificationChannelController::delete);
        api.post("/notification-channels/:id/test", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, NotificationChannelController::test);
        api.get("/notification-rules", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, NotificationRuleController::list);
        api.post("/notification-rules", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, NotificationRuleController::create);
        api.put("/notification-rules/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, NotificationRuleController::update);
        api.delete("/notification-rules/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, NotificationRuleController::delete);
        api.post("/notification-rules/:id/toggle", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, NotificationRuleController::toggle);
        api.post("/notification-rules/:id/snooze", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, NotificationRuleController::snooze);
        api.post("/notification-history", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, NotificationHistoryController::list);
        api.get("/slos", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(SloController::list));
        api.post("/slos", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(SloController::create));
        api.get("/slos/breached-count", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(SloController::breachedCount));
        api.post("/slos/preview", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Refusal.answering(SloController::preview));
        api.get("/slos/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(SloController::get));
        api.put("/slos/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(SloController::update));
        api.delete("/slos/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(SloController::delete));
        api.post("/slos/:id/series", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Refusal.answering(SloController::series));
    }
}
