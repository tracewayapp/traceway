package com.tracewayapp.traceway.sdkconfig;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.ingest.CaptureProgress;
import com.tracewayapp.traceway.ingest.sessions.RecordingReasons;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.sdkconfig.document.InvalidDocumentException;
import com.tracewayapp.traceway.sdkconfig.document.Trigger;
import com.tracewayapp.traceway.sdkconfig.document.TriggerStep;

import java.util.ArrayList;
import java.util.List;

/** Remote SDK config: rules, on-demand captures and the OpAMP polls that hand them to clients. */
public final class SdkConfigModule implements Module {
    private final List<Thread> workers = new ArrayList<>();

    @Override
    public String name() {
        return "sdkconfig";
    }

    @Override
    public void init(App app) {
        Repositories.register(SdkConfigRepository.class, new SqlSdkConfigRepository());
        CaptureProgress.onDataReceived((projectId, captureId) ->
                CaptureProgressRecorder.SHARED.mark(projectId, captureId, CaptureProgressRecorder.Stage.RECEIVED));
        RecordingReasons.readStepsWith(SdkConfigModule::firedSteps);
    }

    private static RecordingReasons.Steps firedSteps(String triggerId, String json) {
        try {
            List<TriggerStep> steps = Trigger.parseReportedSteps(triggerId, json);
            return new RecordingReasons.Steps(GoJson.encodeString(steps), steps.stream().map(step -> step.match().label()).toList());
        } catch (InvalidDocumentException e) {
            return null;
        }
    }

    @Override
    public void start(App app) {
        workers.add(CaptureProgressRecorder.SHARED.start());
        if (Db.mainDialect() == Dialect.POSTGRES) {
            workers.add(SdkConfigCache.SHARED.listen());
        }
    }

    @Override
    public void stop(App app) {
        workers.forEach(Thread::interrupt);
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        SdkConfigController controller = new SdkConfigController(app.config().opampHeartbeatSeconds());
        api.get("/sdk-config/rules", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, controller::listRules);
        api.post("/sdk-config/rules", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, controller::createRule);
        api.put("/sdk-config/rules/reorder", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, controller::reorderRules);
        api.put("/sdk-config/rules/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, controller::updateRule);
        api.delete("/sdk-config/rules/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, controller::deleteRule);
        api.post("/sdk-config/preview", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, controller::preview);
        api.get("/sdk-config/captures", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, controller::listCaptures);
        api.post("/sdk-config/captures", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, controller::createCapture);
        api.delete("/sdk-config/captures/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, controller::cancelCapture);
    }
}
