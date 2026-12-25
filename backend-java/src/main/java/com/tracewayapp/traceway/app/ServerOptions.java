package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.util.IpAddresses;
import java.util.List;

/**
 * What the server is started with.
 *
 * @param seed                the first user and projects of a server inside another application; null for the installed server,
 *                            which has its bootstrap file
 * @param selfMonitoringToken the project the server reports itself to, {@code ""} when it does not
 * @param trustedProxies      whose forwarding headers count
 */
public record ServerOptions(Config config, SeedData seed, String selfMonitoringToken,
                            List<IpAddresses.Net> trustedProxies) {
    /** The process belongs to the server, not to an application around it. */
    public boolean ownsProcess() {
        return seed == null;
    }
}
