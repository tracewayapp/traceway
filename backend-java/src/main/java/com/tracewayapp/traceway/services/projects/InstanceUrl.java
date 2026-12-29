package com.tracewayapp.traceway.services.projects;

import com.tracewayapp.traceway.monitoring.ConnectionString;
import com.tracewayapp.traceway.services.authserver.Issuer;
import org.springframework.stereotype.Service;

/** The address that SDKs, upload tools and the CLI reach this server at, spelled as they would spell it themselves. */
@Service
public class InstanceUrl {
    private static final String CLOUD = "https://cloud.tracewayapp.com";

    private record Spelling(String address, String spelled) {}

    private final Issuer issuer;
    /** Of the last request: nearly all come in at the same address. */
    private volatile Spelling last = new Spelling("", CLOUD);

    InstanceUrl(Issuer issuer) {
        this.issuer = issuer;
    }

    /** @param origin where the request came in, which counts when the operator did not set APP_BASE_URL */
    public String of(String origin) {
        String address = issuer.of(origin);
        Spelling known = last;
        if (!known.address.equals(address)) {
            known = new Spelling(address, spell(address.isEmpty() ? CLOUD : address));
            last = known;
        }
        return known.spelled;
    }

    private static String spell(String address) {
        try {
            return ConnectionString.normalizeBaseUrl(address);
        } catch (IllegalArgumentException e) {
            return address;
        }
    }
}
