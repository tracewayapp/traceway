package com.tracewayapp.traceway.sdkconfig.opamp;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.http.BodyErrors;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.ingest.IngestPermission;
import com.tracewayapp.traceway.ingest.IngestPermissions;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.sdkconfig.CaptureProgressRecorder.Stage;
import com.tracewayapp.traceway.sdkconfig.CaptureProgressRecorder;
import com.tracewayapp.traceway.sdkconfig.SdkConfigCache;
import com.tracewayapp.traceway.sdkconfig.SdkFrameworks;
import com.tracewayapp.traceway.sdkconfig.document.Evaluation;
import com.tracewayapp.traceway.sdkconfig.document.RenderedSettings;
import com.tracewayapp.traceway.sdkconfig.document.RuleSet;
import com.tracewayapp.traceway.util.GzipReader;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;

/**
 * Answers OpAMP polls over plain HTTP. A poll is evaluated from the complete description in it, so any replica answers any
 * client and nothing is kept per client; the stages a capture reached are written in the background.
 */
@Singleton
public final class OpampController {
    private static final String CONTENT_TYPE = "application/x-protobuf";
    private static final String INSTANCE_UID_HEADER = "OpAMP-Instance-UID";
    private static final int MAX_BODY_BYTES = 64 << 10;
    private static final Duration BODY_IDLE = Duration.ofSeconds(5);
    private static final Duration BODY_TOTAL = Duration.ofSeconds(15);
    private static final Duration UNAVAILABLE_RETRY = Duration.ofSeconds(60);

    private final IngestPermissions ingestPermissions;
    private final SdkConfigCache cache;
    private final CaptureProgressRecorder progress;
    private final long heartbeatSeconds;

    @Inject
    public OpampController(IngestPermissions ingestPermissions, SdkConfigCache cache, CaptureProgressRecorder progress,
            Config config) {
        this.ingestPermissions = ingestPermissions;
        this.cache = cache;
        this.progress = progress;
        this.heartbeatSeconds = config.opampHeartbeatSeconds();
    }

    public void poll(Ctx c) {
        if (!c.contentType().equals(CONTENT_TYPE)) {
            throw new HttpException(415, "OpAMP over HTTP needs Content-Type: application/x-protobuf; WebSocket is not supported");
        }
        Project project = AuthContext.project(c);
        if (project == null || !SdkFrameworks.supportsRemoteConfig(project.framework())) {
            throw HttpException.forbidden("OpAMP is only available for browser, Flutter, iOS, Android and React Native projects");
        }
        byte[] body = readBody(c);
        if (body == null) {
            return;
        }
        AgentPoll poll;
        try {
            poll = AgentPoll.parse(body);
        } catch (IOException e) {
            write(c, 400, ServerAnswer.badRequest("body is not an AgentToServer message"));
            return;
        }
        if (!hasValidInstanceUid(c, poll)) {
            write(c, 400, ServerAnswer.badRequest("instance_uid must be 16 bytes and match the OpAMP-Instance-UID header"));
            return;
        }
        answer(c, project, poll);
    }

    private void answer(Ctx c, Project project, AgentPoll poll) {
        ServerAnswer answer = ServerAnswer.to(poll.instanceUid());
        byte[] instanceUid = poll.instanceUid();
        if (poll.asksForInstanceUid()) {
            instanceUid = Uuids.bytes(Uuids.timeOrdered());
            answer.assignInstanceUid(instanceUid);
        }
        if (poll.disconnects()) {
            write(c, 200, answer);
            return;
        }
        if (poll.description() == null) {
            answer.askForFullState();
            write(c, 200, answer);
            return;
        }
        RuleSet rules;
        try {
            rules = cache.get(project.id());
        } catch (RuntimeException e) {
            Log.error("loading SDK config for OpAMP poll", e);
            c.header("Retry-After", Long.toString(UNAVAILABLE_RETRY.toSeconds()));
            answer.unavailable("remote config is temporarily unavailable", UNAVAILABLE_RETRY);
            write(c, 503, answer);
            return;
        }
        Evaluation result = rules.evaluate(ClientAttributes.of(poll.description()), instanceUid, Instant.now());
        IngestPermission plan = ingestPermissions.of(project);
        RenderedSettings document =
                RenderedSettings.of(result.settings().limitedTo(plan.exceptions(), plan.data(), plan.replay()));
        answer.offerHeartbeat(result.heartbeatSeconds(heartbeatSeconds));
        if (poll.acceptsRemoteConfig()) {
            boolean hasDocument = Arrays.equals(poll.lastConfigHash(), document.hash());
            if (!hasDocument) {
                answer.offerConfig(document);
            }
            Stage stage = hasDocument && poll.hasAppliedConfig() ? Stage.APPLIED : Stage.DELIVERED;
            for (String capture : result.matchedCaptures()) {
                progress.mark(project.id(), UUID.fromString(capture), stage);
            }
        }
        write(c, 200, answer);
    }

    /** The decompressed body, or null once the request is answered. */
    private static byte[] readBody(Ctx c) {
        c.guardBody(BODY_IDLE, BODY_TOTAL);
        c.limitBody(MAX_BODY_BYTES);
        try {
            byte[] body;
            if (c.header("Content-Encoding").equalsIgnoreCase("gzip")) {
                try (GzipReader content = new GzipReader(c.bodyStream())) {
                    body = content.readNBytes(MAX_BODY_BYTES + 1);
                }
            } else {
                body = c.body();
            }
            if (body.length > MAX_BODY_BYTES) {
                throw new BodyErrors.MaxBytesException(MAX_BODY_BYTES);
            }
            return body;
        } catch (IOException e) {
            BodyErrors.Rejection rejection = BodyErrors.classify(e);
            if (rejection == null) {
                write(c, 400, ServerAnswer.badRequest("unreadable body"));
            } else if (rejection.status() == 413) {
                // OpAMP clients must not send it again.
                c.status(413);
            } else {
                c.json(rejection.status(), GoJson.error(rejection.message()));
            }
            return null;
        }
    }

    private static boolean hasValidInstanceUid(Ctx c, AgentPoll poll) {
        byte[] uid = poll.instanceUid();
        String header = c.header(INSTANCE_UID_HEADER);
        return uid.length == 16 && (header.isEmpty() || Uuids.of(uid).equals(Uuids.parse(header)));
    }

    private static void write(Ctx c, int status, ServerAnswer answer) {
        c.data(status, CONTENT_TYPE, answer.encode());
    }
}
