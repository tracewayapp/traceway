package example;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.ext.Traceway;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** An application with a purpose of its own that brings a server for its telemetry. */
public final class HostApplication {
    private HostApplication() {}

    public static void main(String[] args) throws Exception {
        int port = freePort();
        AtomicBoolean stopped = new AtomicBoolean();
        AtomicReference<Db> db = new AtomicReference<>();
        Traceway traceway = Traceway.embedded()
                .port(port)
                .sqlitePath("traceway.db")
                .defaultUser("owner@example.com", "a long password")
                .defaultProject("Android App", "android", "android-token")
                .defaultProject("iOS App", "ios", "ios-token")
                .disableLogging()
                .extension(server -> server.onShutdown(_ -> stopped.set(true)).afterStartup(running -> db.set(running.db())))
                .start();
        HttpRequest login = HttpRequest.newBuilder(URI.create("http://localhost:" + traceway.port() + "/api/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"owner@example.com\",\"password\":\"a long password\"}")).build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            System.out.println("signed in: " + client.send(login, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        List<String> dashboards = db.get().transaction(tx -> tx.createQuery("SELECT name FROM dashboards ORDER BY id").mapTo(String.class).list());
        System.out.println("dashboards: " + String.join(", ", dashboards));
        traceway.shutdown(Duration.ofSeconds(10));
        System.out.println("stopped: " + stopped.get());
        System.exit(0);
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
