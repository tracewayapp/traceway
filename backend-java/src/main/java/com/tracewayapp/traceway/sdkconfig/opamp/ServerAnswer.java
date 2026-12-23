package com.tracewayapp.traceway.sdkconfig.opamp;

import com.tracewayapp.traceway.sdkconfig.document.RenderedSettings;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** An OpAMP {@code ServerToAgent} message. What is null or zero is left out. */
final class ServerAnswer {
    enum ErrorType {
        BAD_REQUEST(1), UNAVAILABLE(2);

        private final int number;

        ErrorType(int number) {
            this.number = number;
        }
    }

    /** Names the settings document in the client's config map. */
    static final String CONFIG_NAME = "traceway";

    private static final long FLAG_REPORT_FULL_STATE = 1;
    private static final long ACCEPTS_STATUS = 1;
    private static final long OFFERS_REMOTE_CONFIG = 1 << 1;
    private static final long OFFERS_CONNECTION_SETTINGS = 1 << 5;
    private static final long CAPABILITIES = ACCEPTS_STATUS | OFFERS_REMOTE_CONFIG | OFFERS_CONNECTION_SETTINGS;

    private final byte[] instanceUid;
    private final long capabilities;
    private ProtoWriter error;
    private RenderedSettings remoteConfig;
    private long heartbeatSeconds;
    private boolean reportFullState;
    private byte[] newInstanceUid;

    private ServerAnswer(byte[] instanceUid, long capabilities) {
        this.instanceUid = instanceUid;
        this.capabilities = capabilities;
    }

    static ServerAnswer to(byte[] instanceUid) {
        return new ServerAnswer(instanceUid, CAPABILITIES);
    }

    static ServerAnswer badRequest(String message) {
        ServerAnswer answer = new ServerAnswer(new byte[0], 0);
        answer.error = error(ErrorType.BAD_REQUEST, message);
        return answer;
    }

    private static ProtoWriter error(ErrorType type, String message) {
        return new ProtoWriter().number(1, type.number).text(2, message);
    }

    void unavailable(String message, Duration retryAfter) {
        error = error(ErrorType.UNAVAILABLE, message).message(3, new ProtoWriter().number(1, retryAfter.toNanos()));
    }

    void assignInstanceUid(byte[] uid) {
        newInstanceUid = uid;
    }

    /** Asks the client to send everything again, not only what changed. */
    void askForFullState() {
        reportFullState = true;
    }

    void offerHeartbeat(long seconds) {
        heartbeatSeconds = seconds;
    }

    void offerConfig(RenderedSettings settings) {
        remoteConfig = settings;
    }

    byte[] encode() {
        ProtoWriter out = new ProtoWriter().bytes(1, instanceUid);
        if (error != null) {
            out.message(2, error);
        }
        if (remoteConfig != null) {
            ProtoWriter document = new ProtoWriter().bytes(1, remoteConfig.body()).text(2, "application/json");
            ProtoWriter entry = new ProtoWriter().text(1, CONFIG_NAME).message(2, document);
            out.message(3, new ProtoWriter().message(1, new ProtoWriter().message(1, entry)).bytes(2, remoteConfig.hash()));
        }
        if (heartbeatSeconds != 0) {
            byte[] hash = RenderedSettings.sha256(Long.toString(heartbeatSeconds).getBytes(StandardCharsets.UTF_8));
            out.message(4, new ProtoWriter().bytes(1, hash).message(2, new ProtoWriter().number(4, heartbeatSeconds)));
        }
        out.number(6, reportFullState ? FLAG_REPORT_FULL_STATE : 0);
        out.number(7, capabilities);
        if (newInstanceUid != null) {
            out.message(8, new ProtoWriter().bytes(1, newInstanceUid));
        }
        return out.toByteArray();
    }
}
