package com.tracewayapp.traceway.web.server;

import com.tracewayapp.traceway.app.ServerOptions;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.server.NetworkConnector;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.thread.VirtualThreadPool;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jetty.servlet.JettyServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;

import static org.junit.jupiter.api.Assertions.assertTrue;

class JettyConfigurationTest {
    private static final int REQUESTS = 400;

    @Test
    void requestsThatWaitKeepNoOthersOut() throws Exception {
        CountDownLatch arrived = new CountDownLatch(REQUESTS);
        CountDownLatch answer = new CountDownLatch(1);
        List<Server> servers = new ArrayList<>();
        JettyServletWebServerFactory factory = new JettyServletWebServerFactory();
        factory.setThreadPool(new VirtualThreadPool());
        Config config = new Config(Storage.SQLITE, name -> name.equals("PORTS") ? "0" : "");
        new JettyConfiguration().jetty(new ServerOptions(config, null, "", List.of()), new InProcessHttp()).customize(factory);
        factory.addServerCustomizers(servers::add);
        WebServer server = factory.getWebServer(context -> context.addServlet("waiting", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                arrived.countDown();
                try {
                    answer.await();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
        }).addMapping("/"));
        server.start();
        List<Socket> clients = new ArrayList<>();
        try {
            int port = ((NetworkConnector) servers.getFirst().getConnectors()[0]).getLocalPort();
            for (int i = 0; i < REQUESTS; i++) {
                Socket client = new Socket(InetAddress.getLoopbackAddress(), port);
                clients.add(client);
                client.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            }
            assertTrue(arrived.await(20, TimeUnit.SECONDS), () -> arrived.getCount() + " requests wait for others to end");
        } finally {
            answer.countDown();
            for (Socket client : clients) {
                client.close();
            }
            server.stop();
        }
    }
}
