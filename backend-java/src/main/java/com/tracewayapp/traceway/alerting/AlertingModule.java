package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.Stub;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Transactional;

/**
 * The alerting domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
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
    public void routes(App app, Router.Group api, Router.Group root) {
        if (app.config().emailPreviewEnabled.equals("true")) {
            api.get("/email-preview", Stub.todo("EmailPreviewController.Index"));
            api.get("/email-preview/:template", Stub.todo("EmailPreviewController.Show"));
        }
        api.get("/notification-channels", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("NotificationChannelController.List"));
        api.post("/notification-channels", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("NotificationChannelController.Create"));
        api.put("/notification-channels/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("NotificationChannelController.Update"));
        api.delete("/notification-channels/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("NotificationChannelController.Delete"));
        api.post("/notification-channels/:id/test", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Stub.todo("NotificationChannelController.Test"));
        api.get("/notification-rules", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("NotificationRuleController.List"));
        api.post("/notification-rules", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("NotificationRuleController.Create"));
        api.put("/notification-rules/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("NotificationRuleController.Update"));
        api.delete("/notification-rules/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("NotificationRuleController.Delete"));
        api.post("/notification-rules/:id/toggle", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("NotificationRuleController.Toggle"));
        api.post("/notification-rules/:id/snooze", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("NotificationRuleController.Snooze"));
        api.post("/notification-history", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("NotificationHistoryController.List"));
        api.get("/slos", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SLOController.List"));
        api.post("/slos", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SLOController.Create"));
        api.get("/slos/breached-count", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SLOController.BreachedCount"));
        api.post("/slos/preview", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SLOController.Preview"));
        api.get("/slos/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SLOController.Get"));
        api.put("/slos/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SLOController.Update"));
        api.delete("/slos/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SLOController.Delete"));
        api.post("/slos/:id/series", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SLOController.Series"));
    }
}
