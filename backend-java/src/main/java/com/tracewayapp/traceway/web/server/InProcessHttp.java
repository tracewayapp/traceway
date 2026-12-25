package com.tracewayapp.traceway.web.server;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.LocalConnector;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.BufferUtil;
import org.springframework.stereotype.Component;

/** Sends requests of this process to its own API, without a socket. */
@Component
public class InProcessHttp {
    private volatile LocalConnector connector;

    LocalConnector connect(Server server, HttpConfiguration configuration) {
        connector = new LocalConnector(server, null, null, null, 1, new HttpConnectionFactory(configuration));
        return connector;
    }

    /**
     * Head and body of the request and of its answer are as they would be on the wire.
     *
     * @return the whole answer, or null when it takes longer than the timeout
     */
    public byte[] exchange(byte[] request, Duration timeout) throws IOException {
        try {
            ByteBuffer answer = connector.getResponse(ByteBuffer.wrap(request), false, timeout.toMillis(), TimeUnit.MILLISECONDS);
            return answer == null ? null : BufferUtil.toArray(answer);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }
}
