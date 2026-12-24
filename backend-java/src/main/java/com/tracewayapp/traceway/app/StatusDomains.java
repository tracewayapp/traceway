package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.http.Ctx;

/** {@code controllers.StatusPageForHost}: the public status pages served on a domain of their own. */
public interface StatusDomains {
    /** The status page a Host header names. */
    record StatusPage(String name, String slug, String description) {}

    /** The public status page whose custom domain is {@code host}, or null. */
    StatusPage forHost(Ctx c, String host) throws Exception;
}
