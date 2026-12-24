package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.netguard.Netguard;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/** {@code notifications.ValidateOutboundURL}. */
@Singleton
public final class Egress {
    private final Config config;

    @Inject
    Egress(Config config) {
        this.config = config;
    }

    /** Null when personal deliveries may go to this URL, else the message to show. */
    public String validateUrl(String url) {
        return Netguard.validateUrl(url, config.allowPrivateNotificationTargets.equals("true"));
    }
}
