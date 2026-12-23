package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.app.Stub;
import com.tracewayapp.traceway.http.Handler;

/** {@code UseSetupAuth} (the {@code tws_} setup tokens). Not ported yet: refuses every request. */
public final class SetupAuth {
    private SetupAuth() {}

    public static final Handler USE_SETUP_AUTH = Stub.deny("UseSetupAuth");
}
