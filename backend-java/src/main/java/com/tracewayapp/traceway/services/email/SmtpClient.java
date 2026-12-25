package com.tracewayapp.traceway.services.email;

import com.tracewayapp.traceway.config.SmtpSettings;
import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.Dialer;
import com.tracewayapp.traceway.net.HostPort;
import com.tracewayapp.traceway.net.Tls;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Hands a message to the mail server: over TLS when the server offers it, with a certificate the system trusts, and with a
 * login when one is set. The password never leaves this machine in the clear.
 */
final class SmtpClient {
    /** For the whole conversation. */
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final Set<String> THIS_MACHINE = Set.of("localhost", "127.0.0.1", "::1");

    private final SmtpSettings settings;

    SmtpClient(SmtpSettings settings) {
        this.settings = settings;
    }

    void send(String from, List<String> to, byte[] message) throws IOException {
        try (CallContext ctx = CallContext.withTimeout(LIMIT);
             Socket connection = Dialer.DIRECT.dial(ctx, new HostPort(settings.host(), settings.port()))) {
            Session session = new Session(connection);
            session.expect(220);
            boolean encrypted = false;
            if (session.hello().stream().anyMatch(line -> line.toUpperCase(Locale.ROOT).startsWith("STARTTLS"))) {
                session.command("STARTTLS", 220);
                session = new Session(Tls.handshake(ctx, connection, settings.host(), Tls.Config.DEFAULT).socket());
                session.hello();
                encrypted = true;
            }
            if (!settings.username().isEmpty()) {
                if (!encrypted && !THIS_MACHINE.contains(settings.host())) {
                    throw new IOException("SMTP auth failed: unencrypted connection");
                }
                String credentials = "\0" + settings.username() + "\0" + settings.password();
                session.command("AUTH PLAIN "
                        + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)), 235);
            }
            session.command("MAIL FROM:<" + from + ">", 250);
            for (String recipient : to) {
                session.command("RCPT TO:<" + recipient + ">", 250, 251);
            }
            session.command("DATA", 354);
            session.data(message);
            session.command("QUIT", 221);
        }
    }

    private static final class Session {
        private final BufferedReader in;
        private final OutputStream out;

        Session(Socket socket) throws IOException {
            this.in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            this.out = socket.getOutputStream();
        }

        List<String> hello() throws IOException {
            return command("EHLO localhost", 250);
        }

        List<String> command(String line, int... codes) throws IOException {
            out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return expect(codes);
        }

        void data(byte[] message) throws IOException {
            String text = new String(message, StandardCharsets.UTF_8);
            StringBuilder b = new StringBuilder();
            for (String line : text.split("\r\n", -1)) {
                b.append(line.startsWith(".") ? "." + line : line).append("\r\n");
            }
            b.append(".\r\n");
            out.write(b.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            expect(250);
        }

        List<String> expect(int... codes) throws IOException {
            List<String> lines = new ArrayList<>();
            while (true) {
                String line = in.readLine();
                if (line == null) {
                    throw new IOException("SMTP connection closed");
                }
                if (line.length() < 3) {
                    throw new IOException("SMTP short response: " + line);
                }
                lines.add(line.length() > 4 ? line.substring(4) : "");
                if (line.length() == 3 || line.charAt(3) != '-') {
                    int code = Integer.parseInt(line.substring(0, 3));
                    for (int c : codes) {
                        if (c == code) {
                            return lines;
                        }
                    }
                    throw new IOException(line);
                }
            }
        }
    }
}
