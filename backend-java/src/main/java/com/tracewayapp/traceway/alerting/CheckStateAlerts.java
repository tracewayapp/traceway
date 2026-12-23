package com.tracewayapp.traceway.alerting;

import org.jdbi.v3.core.Handle;

final class CheckStateAlerts {
    private CheckStateAlerts() {}

    static Runnable persist(Handle tx, CheckAlerts.Transition transition) throws Exception {
        return () -> {};
    }
}
