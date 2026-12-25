package com.tracewayapp.traceway.security;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.synthetics.SyntheticRunner;
import com.tracewayapp.traceway.repositories.transactional.SyntheticRunnerRepository;
import com.tracewayapp.traceway.util.Utf8;
import com.tracewayapp.traceway.web.ApiRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/**
 * Admits remote browser runners. They are part of the operator's own infrastructure and share one secret; the name a
 * runner reports registers it, at most once a minute, and is what its claims are kept under.
 */
@Component
class RunnerSecrets {
    private static final Duration TOUCH_INTERVAL = Duration.ofMinutes(1);
    private static final int MAX_NAME_BYTES = 200;

    private record Seen(SyntheticRunner runner, Instant at) {}

    private final Db db;
    private final SyntheticRunnerRepository syntheticRunnerRepository;
    private final String secret;
    private final Map<String, Seen> seen = new ConcurrentHashMap<>();

    RunnerSecrets(Db db, SyntheticRunnerRepository syntheticRunnerRepository, Config config) {
        this.db = db;
        this.syntheticRunnerRepository = syntheticRunnerRepository;
        this.secret = config.synthetics().runnerSecret();
    }

    void require(ApiRequest request) {
        if (secret.isEmpty()) {
            throw new ApiException(401, "Runner support is not enabled on this instance: set SYNTHETICS_RUNNER_SECRET");
        }
        if (!HealthTokens.sameSecret(request.header(HttpHeaders.AUTHORIZATION), "Bearer " + secret)) {
            throw new ApiException(401, "Invalid runner secret");
        }
        String name = request.header(RunnerSecret.NAME_HEADER).strip();
        request.setAttribute(Caller.RUNNER,
                register(name.isEmpty() ? "unnamed" : Utf8.head(name, MAX_NAME_BYTES), request.header(RunnerSecret.VERSION_HEADER)));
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
            SyntheticRunner runner = db.transaction(() -> syntheticRunnerRepository.upsertSeen(name, version, now));
            seen.put(name, new Seen(runner, now));
            return runner;
        } catch (RuntimeException e) {
            Log.error("failed to register runner \"" + name + "\"", e);
            return known != null ? known.runner() : new SyntheticRunner(0, name, version, now, now);
        }
    }
}
