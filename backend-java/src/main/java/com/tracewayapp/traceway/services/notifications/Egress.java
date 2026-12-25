package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.net.Netguard;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** Where a user's own webhook may lead, so that nobody reaches the server's network through it. */
@Service
public class Egress {
    private final Config config;

    Egress(Config config) {
        this.config = config;
    }

    /** Null when personal deliveries may go to this URL, else the message to show. */
    public @Nullable String validateUrl(String url) {
        return Netguard.validateUrl(url, config.security().privateAlertTargets());
    }
}
