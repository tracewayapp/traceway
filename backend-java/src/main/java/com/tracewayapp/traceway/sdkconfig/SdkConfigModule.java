package com.tracewayapp.traceway.sdkconfig;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Transactional;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.ArrayList;
import java.util.List;

/** Remote SDK config: rules, on-demand captures and the OpAMP polls that hand them to clients. */
@Singleton
public final class SdkConfigModule implements Module {
    private final CaptureProgressRecorder captureProgressRecorder;
    private final Db db;
    private final SdkConfigCache sdkConfigCache;
    private final SdkConfigController sdkConfigController;
    private final AppAuth appAuth;
    private final Access access;
    private final Transactional transactional;
    private final List<Thread> workers = new ArrayList<>();

    @Inject
    SdkConfigModule(CaptureProgressRecorder captureProgressRecorder, Db db, SdkConfigCache sdkConfigCache,
            SdkConfigController sdkConfigController, AppAuth appAuth, Access access, Transactional transactional) {
        this.captureProgressRecorder = captureProgressRecorder;
        this.db = db;
        this.sdkConfigCache = sdkConfigCache;
        this.sdkConfigController = sdkConfigController;
        this.appAuth = appAuth;
        this.access = access;
        this.transactional = transactional;
    }

    @Override
    public String name() {
        return "sdkconfig";
    }

    @Override
    public void start(App app) {
        workers.add(captureProgressRecorder.start());
        if (db.mainDialect() == Dialect.POSTGRES) {
            workers.add(sdkConfigCache.listen());
        }
    }

    @Override
    public void stop(App app) {
        workers.forEach(Thread::interrupt);
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        SdkConfigController controller = sdkConfigController;
        api.get("/sdk-config/rules", appAuth::authenticate, access::requireProject, transactional::handle, controller::listRules);
        api.post("/sdk-config/rules", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, controller::createRule);
        api.put("/sdk-config/rules/reorder", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, controller::reorderRules);
        api.put("/sdk-config/rules/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, controller::updateRule);
        api.delete("/sdk-config/rules/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, controller::deleteRule);
        api.post("/sdk-config/preview", appAuth::authenticate, access::requireProject, transactional::handle, controller::preview);
        api.get("/sdk-config/captures", appAuth::authenticate, access::requireProject, transactional::handle, controller::listCaptures);
        api.post("/sdk-config/captures", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, controller::createCapture);
        api.delete("/sdk-config/captures/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, controller::cancelCapture);
    }
}
