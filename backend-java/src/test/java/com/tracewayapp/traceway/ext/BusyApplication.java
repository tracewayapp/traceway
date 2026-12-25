package com.tracewayapp.traceway.ext;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Asks a server for its health while a virtual thread, as every request has one, computes without a pause. */
final class BusyApplication {
    private BusyApplication() {}

    public static void main(String[] args) throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Traceway traceway = Traceway.embedded().port(port).sqlitePath("traceway.db").disableLogging().start();
        Thread.startVirtualThread(() -> {
            while (true) {
                Thread.onSpinWait();
            }
        });
        HttpRequest health = HttpRequest.newBuilder(URI.create("http://localhost:" + traceway.port() + "/health"))
                .timeout(Duration.ofSeconds(20)).build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            System.out.println("health: " + client.send(health, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        Runtime.getRuntime().halt(0);
    }
}
