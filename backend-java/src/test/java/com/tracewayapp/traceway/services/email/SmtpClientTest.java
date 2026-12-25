package com.tracewayapp.traceway.services.email;

import com.tracewayapp.traceway.config.SmtpSettings;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Against a relay that offers a login and no TLS. */
class SmtpClientTest {
    private final List<String> heard = new CopyOnWriteArrayList<>();
    private ServerSocket relay;

    @BeforeEach
    void start() throws IOException {
        relay = new ServerSocket(0, 5, InetAddress.getByName("0.0.0.0"));
        Thread.startVirtualThread(() -> {
            while (!relay.isClosed()) {
                try (Socket client = relay.accept()) {
                    talk(client);
                } catch (IOException e) {
                    // The client left or the test is over.
                }
            }
        });
    }

    @AfterEach
    void stop() throws IOException {
        relay.close();
    }

    private void talk(Socket client) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
        String answer = "220 relay ESMTP";
        boolean data = false;
        while (answer != null) {
            client.getOutputStream().write((answer + "\r\n").getBytes(StandardCharsets.UTF_8));
            String line = in.readLine();
            while (data && line != null && !line.equals(".")) {
                heard.add(line);
                line = in.readLine();
            }
            if (line == null) {
                return;
            }
            heard.add(line);
            data = line.equals("DATA");
            answer = switch (line.split(" ")[0]) {
                case "EHLO" -> "250-relay\r\n250 AUTH PLAIN";
                case "AUTH" -> "235 welcome";
                case "DATA" -> "354 go on";
                case "QUIT" -> "221 bye";
                default -> "250 OK";
            };
        }
    }

    private void send(String host) throws IOException {
        new SmtpClient(new SmtpSettings(true, host, relay.getLocalPort(), "mailer", "secret", ""))
                .send("from@example.com", List.of("to@example.com"), "Subject: x\r\n\r\n.dot".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void sendsAMessage() throws IOException {
        send("127.0.0.1");
        assertEquals(List.of("EHLO localhost", "AUTH PLAIN AG1haWxlcgBzZWNyZXQ=", "MAIL FROM:<from@example.com>",
                "RCPT TO:<to@example.com>", "DATA", "Subject: x", "", "..dot", ".", "QUIT"), heard);
    }

    @Test
    void thePasswordNeverGoesOverTheNetworkInTheClear() {
        assertEquals("SMTP auth failed: unencrypted connection", assertThrows(IOException.class, () -> send("127.0.0.2")).getMessage());
        assertFalse(heard.stream().anyMatch(line -> line.startsWith("AUTH")), heard.toString());
    }
}
