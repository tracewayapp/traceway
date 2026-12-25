package com.tracewayapp.traceway.services.email;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.config.SmtpSettings;
import com.tracewayapp.traceway.db.ResourceFiles;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.springframework.stereotype.Service;

/**
 * The one way mail leaves the process. Renders a template from {@code emailtemplates/}, builds a
 * {@code multipart/alternative} message (plain text first, quoted-printable) and talks SMTP: STARTTLS when offered, AUTH
 * PLAIN when SMTP_USERNAME is set. With SMTP_ENABLED off it logs the plain text instead.
 */
@Service
public class EmailService {
    public static final String COLOR_CRITICAL = "#cf222e";
    public static final String COLOR_WARNING = "#9a6700";
    public static final String COLOR_INFO = "#0969da";
    static final int SMTP_TIMEOUT_MS = 10_000;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US);

    private final Config config;
    private final Map<String, GoTemplate> templates = new ConcurrentHashMap<>();

    EmailService(Config config, List<EmailTemplate> added) {
        this.config = config;
        added.forEach(template -> templates.put(template.name(), GoTemplate.parse(template.source())));
    }

    /**
     * @param text the plain-text alternative, which must stand on its own
     * @param data the template's payload, {@code {{.Data.X}}}
     */
    public record Email(List<String> to, String subject, String text, String template, Object data, String replyTo,
                        String title, String badge, String badgeColor, String url, String footer, String logoUrl) {
        public static Email of(List<String> to, String subject, String text, String template, Object data, String title,
                               String url, String footer) {
            return new Email(to, subject, text, template, data, "", title, "", "", url, footer, "");
        }
    }

    /** Says at the start whether emails leave the process. */
    public void announce() {
        if (enabled()) {
            Log.info("Email service initialized with SMTP");
        } else {
            Log.info("Email service initialized in log-only mode (SMTP disabled)");
        }
    }

    public boolean enabled() {
        return config.smtp().enabled();
    }

    /** The origin links in emails point at: APP_BASE_URL, or the Vite dev origin. Never the request's host. */
    public String baseUrl() {
        return config.server().linkUrl();
    }

    GoTemplate template(String name) {
        return templates.computeIfAbsent(name, n -> {
            byte[] data = ResourceFiles.read("emailtemplates/" + n + ".gohtml");
            if (data == null) {
                throw new IllegalArgumentException("failed to render email template \"" + n + "\": no such template");
            }
            return GoTemplate.parse(new String(data, StandardCharsets.UTF_8));
        });
    }

    /** {@code RenderEmail}: the HTML part. */
    public String render(Email email) {
        Email e = email.logoUrl().isEmpty()
                ? new Email(email.to(), email.subject(), email.text(), email.template(), email.data(), email.replyTo(),
                email.title(), email.badge(), email.badgeColor(), email.url(), email.footer(), baseUrl() + "/traceway-mark.png")
                : email;
        return template(e.template()).render(e);
    }

    static String sanitize(String v) {
        return v.replace("\r", "").replace("\n", "");
    }

    /** {@code SendEmail}. */
    public void send(Email email) throws IOException {
        if (email.to().isEmpty()) {
            throw new IOException("no recipients");
        }
        List<String> recipients = email.to().stream().map(EmailService::sanitize).toList();
        String subject = sanitize(email.subject());
        if (!enabled()) {
            Log.local("[EMAIL LOG] To: %s\nSubject: %s\nBody:\n%s", String.join(", ", recipients), subject, email.text());
            return;
        }
        String html = render(email);
        String from = config.smtp().from();
        StringBuilder head = new StringBuilder();
        head.append("From: ").append(Addresses.header(from)).append("\r\n");
        head.append("To: ").append(String.join(", ", recipients.stream().map(Addresses::header).toList())).append("\r\n");
        if (!email.replyTo().isEmpty()) {
            head.append("Reply-To: ").append(Addresses.header(email.replyTo())).append("\r\n");
        }
        head.append("Subject: ").append(Mime.qEncode(subject)).append("\r\n");
        head.append("Date: ").append(ZonedDateTime.now().format(DATE)).append("\r\n");
        head.append("MIME-Version: 1.0\r\n");
        String boundary = randomBoundary();
        head.append("Content-Type: multipart/alternative; boundary=\"").append(boundary).append("\"\r\n\r\n");
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        msg.writeBytes(head.toString().getBytes(StandardCharsets.UTF_8));
        boolean first = true;
        for (String[] part : new String[][] {{"text/plain; charset=utf-8", email.text()}, {"text/html; charset=utf-8", html}}) {
            msg.writeBytes(((first ? "" : "\r\n") + "--" + boundary + "\r\n"
                    + "Content-Transfer-Encoding: quoted-printable\r\n"
                    + "Content-Type: " + part[0] + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            msg.writeBytes(Mime.quotedPrintable(part[1]).getBytes(StandardCharsets.US_ASCII));
            first = false;
        }
        msg.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        String envelopeFrom = Addresses.envelope(from);
        List<String> envelopeTo = new ArrayList<>();
        for (String r : recipients) {
            envelopeTo.add(Addresses.envelope(r));
        }
        smtp(envelopeFrom, envelopeTo, msg.toByteArray());
    }

    private static String randomBoundary() {
        byte[] b = new byte[30];
        new SecureRandom().nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    void smtp(String from, List<String> to, byte[] message) throws IOException {
        SmtpSettings settings = config.smtp();
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(settings.host(), settings.port()), SMTP_TIMEOUT_MS);
        socket.setSoTimeout(SMTP_TIMEOUT_MS);
        try {
            Session s = new Session(socket);
            s.expect(220);
            List<String> ext = s.ehlo();
            if (ext.stream().anyMatch(l -> l.toUpperCase().startsWith("STARTTLS"))) {
                s.command("STARTTLS", 220);
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket tls = (SSLSocket) factory.createSocket(socket, settings.host(), settings.port(), true);
                tls.startHandshake();
                s = new Session(tls);
                ext = s.ehlo();
            }
            if (!settings.username().isEmpty()) {
                String credentials = "\0" + settings.username() + "\0" + settings.password();
                s.command("AUTH PLAIN " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)), 235);
            }
            s.command("MAIL FROM:<" + from + ">", 250);
            for (String r : to) {
                s.command("RCPT TO:<" + r + ">", 250, 251);
            }
            s.command("DATA", 354);
            s.data(message);
            s.expect(250);
            s.command("QUIT", 221);
        } finally {
            socket.close();
        }
    }

    private static final class Session {
        final BufferedReader in;
        final OutputStream out;

        Session(Socket socket) throws IOException {
            this.in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            this.out = socket.getOutputStream();
        }

        List<String> ehlo() throws IOException {
            out.write("EHLO localhost\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return expect(250);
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
