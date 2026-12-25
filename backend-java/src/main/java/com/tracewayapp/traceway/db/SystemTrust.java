package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.net.Tls;
import java.util.Properties;
import org.postgresql.ssl.WrappedFactory;

/**
 * Has the PostgreSQL driver check a server against the system's certificates, as lib/pq does. By itself it wants a root.crt
 * of its own in the home directory.
 */
public final class SystemTrust extends WrappedFactory {
    /** The signature the driver looks for. */
    public SystemTrust(Properties settings) {
        factory = Tls.systemContext().getSocketFactory();
    }
}
