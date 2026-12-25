package com.tracewayapp.traceway.web.server;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.monitoring.Monitoring;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;

/**
 * One of the ports of {@code PORTS}. A port that is taken is logged and left out, as long as the server can listen on another.
 */
final class PortConnector extends ServerConnector {
    /** How many ports have not been tried, and whether one was opened. */
    static final class Ports {
        private final String setting;
        private final AtomicInteger untried;
        private volatile boolean listening;

        Ports(String setting, int count) {
            this.setting = setting;
            this.untried = new AtomicInteger(count);
        }
    }

    /** The system lowers it to what it allows. Java's own 50 make the clients of a restarted server wait and try again. */
    private static final int ACCEPT_QUEUE = 65_535;

    private final String port;
    private final Ports ports;
    private boolean open;

    PortConnector(Server server, String port, HttpConfiguration configuration, Ports ports) {
        super(server, 1, 1, new HttpConnectionFactory(configuration));
        this.ports = ports;
        this.port = port;
        setIdleTimeout(configuration.getIdleTimeout());
        setReuseAddress(true);
        setAcceptQueueSize(ACCEPT_QUEUE);
    }

    @Override
    protected void doStart() throws Exception {
        int left = ports.untried.decrementAndGet();
        try {
            setPort(Integer.parseInt(port));
            open();
        } catch (IOException | NumberFormatException e) {
            Log.warn("not listening on :%s: %s", port, e.getMessage());
            Monitoring.captureException(new IOException("could not listen on :" + port, e));
            if (left == 0 && !ports.listening) {
                throw new IllegalStateException("could not listen on any port in PORTS=\"" + ports.setting + "\"");
            }
            return;
        }
        open = true;
        ports.listening = true;
        super.doStart();
        Log.info("Starting server on [::]:%d", getLocalPort());
    }

    @Override
    protected void doStop() throws Exception {
        if (open) {
            super.doStop();
        }
    }
}
