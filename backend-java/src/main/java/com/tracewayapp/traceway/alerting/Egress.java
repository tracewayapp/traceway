package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.netguard.Netguard;

/** {@code notifications.ValidateOutboundURL}. */
public final class Egress {
    private Egress() {}

    /** Null when personal deliveries may go to this URL, else the message to show. */
    public static String validateUrl(String url) {
        return Netguard.validateUrl(url, AlertingModule.config().allowPrivateNotificationTargets.equals("true"));
    }
}
