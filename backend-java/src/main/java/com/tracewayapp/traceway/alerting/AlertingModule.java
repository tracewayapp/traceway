package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.outbox.Drain;
import com.tracewayapp.traceway.outbox.Outbox;
import com.tracewayapp.traceway.projects.ProjectHooks;
import com.tracewayapp.traceway.slo.SloController;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * The alerting domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
@Singleton
public final class AlertingModule implements Module {
    private final Config config;
    private final ProjectHooks projectHooks;
    private final Outbox outbox;
    private final Drain drain;
    private final Dispatch dispatch;
    private final Evaluator evaluator;
    private final AppAuth appAuth;
    private final Access access;
    private final Transactional transactional;
    private final NotificationChannelController notificationChannelController;
    private final NotificationRuleController notificationRuleController;
    private final NotificationHistoryController notificationHistoryController;
    private final SloController sloController;
    private final EmailPreviewController emailPreviewController;

    @Inject
    AlertingModule(Config config, ProjectHooks projectHooks, Outbox outbox, Drain drain, Dispatch dispatch, Evaluator evaluator,
            AppAuth appAuth, Access access, Transactional transactional,
            NotificationChannelController notificationChannelController, NotificationRuleController notificationRuleController,
            NotificationHistoryController notificationHistoryController, SloController sloController,
            EmailPreviewController emailPreviewController) {
        this.config = config;
        this.projectHooks = projectHooks;
        this.outbox = outbox;
        this.drain = drain;
        this.dispatch = dispatch;
        this.evaluator = evaluator;
        this.appAuth = appAuth;
        this.access = access;
        this.transactional = transactional;
        this.notificationChannelController = notificationChannelController;
        this.notificationRuleController = notificationRuleController;
        this.notificationHistoryController = notificationHistoryController;
        this.sloController = sloController;
        this.emailPreviewController = emailPreviewController;
    }

    @Override
    public String name() {
        return "alerting";
    }


    @Override
    public void init(App app) {
        projectHooks.addBeforeDelete(outbox::cancelForProject);
        drain.configure(dispatch::send, dispatch::onDelivered);
    }

    @Override
    public void start(App app) {
        drain.start(Config.pollSeconds(config.outboxPollSeconds, 15));
        evaluator.start(Config.pollSeconds(config.notificationPollSeconds, 60));
    }

    @Override
    public void stop(App app) {
        evaluator.stop();
        drain.stop();
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        if (app.config().emailPreviewEnabled.equals("true")) {
            api.get("/email-preview", EmailPreviewController::index);
            api.get("/email-preview/:template", emailPreviewController::show);
        }
        api.get("/notification-channels", appAuth::authenticate, access::requireProject, transactional::handle, notificationChannelController::list);
        api.post("/notification-channels", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, notificationChannelController::create);
        api.put("/notification-channels/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, notificationChannelController::update);
        api.delete("/notification-channels/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, notificationChannelController::delete);
        api.post("/notification-channels/:id/test", appAuth::authenticate, access::requireProject, access::requireWrite, notificationChannelController::test);
        api.get("/notification-rules", appAuth::authenticate, access::requireProject, transactional::handle, notificationRuleController::list);
        api.post("/notification-rules", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, notificationRuleController::create);
        api.put("/notification-rules/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, notificationRuleController::update);
        api.delete("/notification-rules/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, notificationRuleController::delete);
        api.post("/notification-rules/:id/toggle", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, notificationRuleController::toggle);
        api.post("/notification-rules/:id/snooze", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, notificationRuleController::snooze);
        api.post("/notification-history", appAuth::authenticate, access::requireProject, notificationHistoryController::list);
        api.get("/slos", appAuth::authenticate, access::requireProject, transactional::handle, sloController::list);
        api.post("/slos", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, sloController::create);
        api.get("/slos/breached-count", appAuth::authenticate, access::requireProject, transactional::handle, sloController::breachedCount);
        api.post("/slos/preview", appAuth::authenticate, access::requireProject, sloController::preview);
        api.get("/slos/:id", appAuth::authenticate, access::requireProject, transactional::handle, sloController::get);
        api.put("/slos/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, sloController::update);
        api.delete("/slos/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, sloController::delete);
        api.post("/slos/:id/series", appAuth::authenticate, access::requireProject, sloController::series);
    }
}
