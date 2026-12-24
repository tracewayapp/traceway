package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.monitors.model.SyntheticRunner;
import com.tracewayapp.traceway.monitors.store.SyntheticRunnerRepository;
import com.tracewayapp.traceway.util.GoBytes;
import com.tracewayapp.traceway.util.GoQuote;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Admits remote browser runners. They are part of the operator's own infrastructure and share one secret; the name a
 * runner reports registers it, at most once a minute, and is what its claims are kept under.
 */
@Singleton
public final class RunnerAuth implements Handler {
    public static final String NAME_HEADER = "X-Traceway-Runner-Name";
    public static final String VERSION_HEADER = "X-Traceway-Runner-Version";
    private static final String RUNNER = "syntheticRunner";
    private static final Duration TOUCH_INTERVAL = Duration.ofMinutes(1);
    private static final int MAX_NAME_BYTES = 200;

    private record Seen(SyntheticRunner runner, Instant at) {}

    private final Db db;
    private final SyntheticRunnerRepository syntheticRunnerRepository;
    private final byte[] secret;
    private final Map<String, Seen> seen = new ConcurrentHashMap<>();

    @Inject
    public RunnerAuth(Db db, SyntheticRunnerRepository syntheticRunnerRepository, Config config) {
        this.db = db;
        this.syntheticRunnerRepository = syntheticRunnerRepository;
        this.secret = config.syntheticsRunnerSecret.getBytes(StandardCharsets.UTF_8);
    }

    public static SyntheticRunner runner(Ctx c) {
        return c.get(RUNNER);
    }

    @Override
    public void handle(Ctx c) throws Exception {
        if (secret.length == 0) {
            c.abortWithStatusJson(401, GoJson.error("Runner support is not enabled on this instance: set SYNTHETICS_RUNNER_SECRET"));
            return;
        }
        String authorization = c.header("Authorization");
        if (!authorization.startsWith("Bearer ")
                || !MessageDigest.isEqual(authorization.substring("Bearer ".length()).getBytes(StandardCharsets.UTF_8), secret)) {
            c.abortWithStatusJson(401, GoJson.error("Invalid runner secret"));
            return;
        }
        String name = c.header(NAME_HEADER).strip();
        c.set(RUNNER, register(name.isEmpty() ? "unnamed" : GoBytes.head(name, MAX_NAME_BYTES), c.header(VERSION_HEADER)));
        c.next();
    }

    /** A database that cannot be written must not keep runners from claiming: the row only shows that they are alive. */
    private SyntheticRunner register(String name, String version) {
        Instant now = Instant.now();
        Seen known = seen.get(name);
        if (known != null && now.isBefore(known.at().plus(TOUCH_INTERVAL))
                && (version.isEmpty() || version.equals(known.runner().version()))) {
            return known.runner();
        }
        try {
            SyntheticRunner runner = db.transaction(tx -> syntheticRunnerRepository.upsertSeen(tx, name, version, now));
            seen.put(name, new Seen(runner, now));
            return runner;
        } catch (RuntimeException e) {
            Log.error("failed to register runner " + GoQuote.quote(name), e);
            return known != null ? known.runner() : new SyntheticRunner(0, name, version, now, now);
        }
    }
}
