package com.tracewayapp.traceway.sdkconfig;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.Stub;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Transactional;

/**
 * The sdkconfig domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
 */
public final class SdkConfigModule implements Module {
    @Override
    public String name() {
        return "sdkconfig";
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/sdk-config/rules", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SdkConfigController.ListRules"));
        api.post("/sdk-config/rules", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SdkConfigController.CreateRule"));
        api.put("/sdk-config/rules/reorder", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SdkConfigController.ReorderRules"));
        api.put("/sdk-config/rules/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SdkConfigController.UpdateRule"));
        api.delete("/sdk-config/rules/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SdkConfigController.DeleteRule"));
        api.post("/sdk-config/preview", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SdkConfigController.Preview"));
        api.get("/sdk-config/captures", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SdkConfigController.ListCaptures"));
        api.post("/sdk-config/captures", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SdkConfigController.CreateCapture"));
        api.delete("/sdk-config/captures/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SdkConfigController.CancelCapture"));
    }
}
