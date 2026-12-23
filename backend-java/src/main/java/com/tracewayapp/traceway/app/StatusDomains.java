package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.http.Ctx;

/**
 * {@code controllers.StatusPageForHost}: the public status page served on a custom domain. The monitors domain
 * installs the resolver; until then no host is a status domain.
 */
public final class StatusDomains {
    private StatusDomains() {}

    /** The status page a Host header names. */
    public record StatusPage(String name, String slug, String description) {}

    public interface Resolver {
        /** The public status page whose custom domain is {@code host} (port stripped by the resolver), or null. */
        StatusPage forHost(Ctx c, String host) throws Exception;
    }

    private static volatile Resolver resolver = (c, host) -> null;

    public static void install(Resolver r) {
        resolver = r;
    }

    public static StatusPage forHost(Ctx c, String host) throws Exception {
        return resolver.forHost(c, host);
    }
}
