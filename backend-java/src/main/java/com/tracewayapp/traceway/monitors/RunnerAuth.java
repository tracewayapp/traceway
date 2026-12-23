package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.app.Stub;
import com.tracewayapp.traceway.http.Handler;

/** {@code UseRunnerAuth} (SYNTHETICS_RUNNER_SECRET + runner self-registration). Not ported yet: refuses every request. */
public final class RunnerAuth {
    private RunnerAuth() {}

    public static final Handler USE_RUNNER_AUTH = Stub.deny("UseRunnerAuth");
}
