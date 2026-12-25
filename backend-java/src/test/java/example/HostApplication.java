package example;

import com.tracewayapp.traceway.ext.Traceway;
import com.tracewayapp.traceway.services.ingest.ReportEvent;
import com.tracewayapp.traceway.services.ingest.ReportListener;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.core.simple.JdbcClient;

/** An application with a purpose of its own that brings a server for its telemetry. */
public final class HostApplication {
    private HostApplication() {}

    public static void main(String[] args) throws Exception {
        int port = freePort();
        Traceway traceway = Traceway.embedded()
                .port(port)
                .sqlitePath("traceway.db")
                .defaultUser("owner@example.com", "a long password")
                .defaultProject("Android App", "android", "android-token")
                .defaultProject("iOS App", "ios", "ios-token")
                .disableLogging()
                .component(UploadCount.class)
                .start();
        HttpRequest login = HttpRequest.newBuilder(URI.create("http://localhost:" + traceway.port() + "/api/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"owner@example.com\",\"password\":\"a long password\"}")).build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            System.out.println("signed in: " + client.send(login, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        UploadCount uploads = traceway.bean(UploadCount.class);
        List<String> dashboards = traceway.bean(JdbcClient.class).sql("SELECT name FROM dashboards ORDER BY id").query(String.class).list();
        System.out.println("dashboards: " + String.join(", ", dashboards));
        traceway.shutdown(Duration.ofSeconds(10));
        System.out.println("stopped: " + uploads.saved);
        System.exit(0);
    }

    /** Counts what the server stored. */
    static class UploadCount implements ReportListener {
        private final AtomicInteger uploads = new AtomicInteger();
        private volatile boolean saved;

        @Override
        public void stored(ReportEvent event) {
            uploads.incrementAndGet();
        }

        @Override
        public void lastStored(Duration timeLeft) {
            System.out.println("uploads: " + uploads.get());
            saved = true;
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
