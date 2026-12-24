package com.tracewayapp.traceway.sdkconfig;

import com.tracewayapp.traceway.ingest.CaptureProgress;
import com.tracewayapp.traceway.ingest.sessions.RecordingReasons;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.sdkconfig.document.InvalidDocumentException;
import com.tracewayapp.traceway.sdkconfig.document.Trigger;
import com.tracewayapp.traceway.sdkconfig.document.TriggerStep;
import dagger.Binds;
import dagger.Provides;
import java.util.List;

/** The repositories of sdkconfig in the main database. */
@dagger.Module
public abstract class SdkConfigBindings {
    private SdkConfigBindings() {}

    @Binds
    abstract SdkConfigRepository sdkConfigRepository(SqlSdkConfigRepository implementation);

    @Provides
    static CaptureProgress.Listener captureProgress(CaptureProgressRecorder recorder) {
        return (projectId, captureId) -> recorder.mark(projectId, captureId, CaptureProgressRecorder.Stage.RECEIVED);
    }

    @Provides
    static RecordingReasons.StepReader stepReader() {
        return SdkConfigBindings::firedSteps;
    }

    private static RecordingReasons.Steps firedSteps(String triggerId, String json) {
        try {
            List<TriggerStep> steps = Trigger.parseReportedSteps(triggerId, json);
            return new RecordingReasons.Steps(GoJson.encodeString(steps), steps.stream().map(step -> step.match().label()).toList());
        } catch (InvalidDocumentException e) {
            return null;
        }
    }
}
