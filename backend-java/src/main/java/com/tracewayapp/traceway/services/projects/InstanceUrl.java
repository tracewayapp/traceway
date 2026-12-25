package com.tracewayapp.traceway.services.projects;

import com.tracewayapp.traceway.monitoring.ConnectionString;
import com.tracewayapp.traceway.services.authserver.Issuer;
import org.springframework.stereotype.Service;

/** The address that SDKs, upload tools and the CLI reach this server at, spelled as they would spell it themselves. */
@Service
public class InstanceUrl {
    private static final String CLOUD = "https://cloud.tracewayapp.com";

    private final Issuer issuer;

    InstanceUrl(Issuer issuer) {
        this.issuer = issuer;
    }

    /** @param origin where the request came in, which counts when the operator did not set APP_BASE_URL */
    public String of(String origin) {
        String address = issuer.of(origin);
        String known = address.isEmpty() ? CLOUD : address;
        try {
            return ConnectionString.normalizeBaseUrl(known);
        } catch (IllegalArgumentException e) {
            return known;
        }
    }
}
