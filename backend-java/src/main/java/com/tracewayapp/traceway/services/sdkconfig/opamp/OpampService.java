package com.tracewayapp.traceway.services.sdkconfig.opamp;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.sdkconfig.CaptureStage;
import com.tracewayapp.traceway.services.ingest.IngestPermissions;
import com.tracewayapp.traceway.services.sdkconfig.CaptureProgressRecorder;
import com.tracewayapp.traceway.services.sdkconfig.SdkConfigCache;
import com.tracewayapp.traceway.services.sdkconfig.document.Evaluation;
import com.tracewayapp.traceway.services.sdkconfig.document.RenderedSettings;
import com.tracewayapp.traceway.services.sdkconfig.document.RuleSet;
import com.tracewayapp.traceway.util.Uuids;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Answers the polls of SDKs. A poll is evaluated from the complete description in it, so any replica answers any client and
 * nothing is kept per client; the stages a capture reached are written in the background.
 */
@Service
public class OpampService {
    private static final Duration UNAVAILABLE_RETRY = Duration.ofSeconds(60);

    private final IngestPermissions ingestPermissions;
    private final SdkConfigCache sdkConfigCache;
    private final CaptureProgressRecorder captureProgressRecorder;
    private final long heartbeatSeconds;

    OpampService(IngestPermissions ingestPermissions, SdkConfigCache sdkConfigCache,
            CaptureProgressRecorder captureProgressRecorder, Config config) {
        this.ingestPermissions = ingestPermissions;
        this.sdkConfigCache = sdkConfigCache;
        this.captureProgressRecorder = captureProgressRecorder;
        this.heartbeatSeconds = config.server().heartbeatSeconds();
    }

    /**
     * @param message     an {@code AgentToServer} message
     * @param instanceUid the client's id as a header names it, {@code ""} without one
     */
    public ServerAnswer answer(Project project, byte[] message, String instanceUid) {
        AgentPoll poll;
        try {
            poll = AgentPoll.parse(message);
        } catch (IOException e) {
            return ServerAnswer.badRequest("body is not an AgentToServer message");
        }
        byte[] uid = poll.instanceUid();
        if (uid.length != 16 || !instanceUid.isEmpty() && !Uuids.of(uid).equals(Uuids.parse(instanceUid))) {
            return ServerAnswer.badRequest("instance_uid must be 16 bytes and match the OpAMP-Instance-UID header");
        }
        return answer(project, poll);
    }

    private ServerAnswer answer(Project project, AgentPoll poll) {
        ServerAnswer answer = ServerAnswer.to(poll.instanceUid());
        byte[] instanceUid = poll.instanceUid();
        if (poll.asksForInstanceUid()) {
            instanceUid = Uuids.bytes(Uuids.timeOrdered());
            answer.assignInstanceUid(instanceUid);
        }
        if (poll.disconnects()) {
            return answer;
        }
        if (poll.description() == null) {
            answer.askForFullState();
            return answer;
        }
        RuleSet rules;
        try {
            rules = sdkConfigCache.get(project.id());
        } catch (RuntimeException e) {
            Log.error("loading SDK config for OpAMP poll", e);
            answer.unavailable("remote config is temporarily unavailable", UNAVAILABLE_RETRY);
            return answer;
        }
        Evaluation result = rules.evaluate(ClientAttributes.of(poll.description()), instanceUid, Instant.now());
        answer.offerHeartbeat(result.heartbeatSeconds(heartbeatSeconds));
        if (poll.acceptsRemoteConfig()) {
            RenderedSettings document = RenderedSettings.of(result.settings(), ingestPermissions.of(project));
            boolean hasDocument = Arrays.equals(poll.lastConfigHash(), document.hash());
            if (!hasDocument) {
                answer.offerConfig(document);
            }
            CaptureStage stage = hasDocument && poll.hasAppliedConfig() ? CaptureStage.APPLIED : CaptureStage.DELIVERED;
            for (String capture : result.matchedCaptures()) {
                captureProgressRecorder.mark(project.id(), UUID.fromString(capture), stage);
            }
        }
        return answer;
    }
}
