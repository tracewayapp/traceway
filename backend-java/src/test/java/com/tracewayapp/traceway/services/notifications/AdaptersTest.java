package com.tracewayapp.traceway.services.notifications;

import com.sun.net.httpserver.HttpServer;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.net.Url;
import com.tracewayapp.traceway.services.outbox.PermanentException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What each adapter sends and refuses. Requests go to a server in this process. */
@ExtendWith(ClosesDatabases.class)
class AdaptersTest {
    private static final Config SETTINGS = new Config(Storage.SQLITE, _ -> "");
    private static final String LINK = "https://traceway.example.com/monitors/1";
    private static final CheckAlerts.Transition DOWN =
            new CheckAlerts.Transition(1, UUID.randomUUID(), "local tcp", 1, "down", "connection refused");
    private static final CheckAlerts.Transition UP = new CheckAlerts.Transition(1, UUID.randomUUID(), "local tcp", 0, "up", "");

    private final List<HttpServer> servers = new ArrayList<>();
    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    private final List<String> hosts = Collections.synchronizedList(new ArrayList<>());

    @AfterEach
    void stop() {
        servers.forEach(s -> s.stop(0));
    }

    /** A server answering every request with the status, Location and body; returns its base URL. */
    private String respond(int status, String location, String body) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            hosts.add(exchange.getRequestHeaders().getFirst("Host"));
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                    + exchange.getRequestHeaders().getFirst("X-Custom") + " "
                    + (exchange.getRequestHeaders().getFirst("X-Traceway-Signature") != null));
            if (location != null) {
                exchange.getResponseHeaders().set("Location", location.isEmpty()
                        ? "http://127.0.0.1:" + server.getAddress().getPort() + exchange.getRequestURI() : location);
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        servers.add(server);
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static NotificationMessage message(String subject, String body, String severity, String url) {
        return NotificationMessage.of(subject, body, severity, url, null);
    }

    private static NotificationMessage linked(NotificationMessage m, String url) {
        return new NotificationMessage(m.subject(), m.body(), "", m.severity(), "", "", url, "", null, m.recovered(), "");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> attachment(NotificationMessage msg) {
        return ((List<Map<String, Object>>) new SlackAdapter("", "", "").payload(msg).get("attachments")).getFirst();
    }

    @Test
    void slackColorsAndLinks() {
        assertEquals("#F44336", attachment(message("s", "b", "critical", "")).get("color"));
        assertEquals("#FF9800", attachment(message("s", "b", "warning", "")).get("color"));
        assertEquals("#2196F3", attachment(message("s", "b", "", "")).get("color"));
        assertEquals("#4CAF50", attachment(Messages.checkRecovered(UP, "api")).get("color"));
        assertEquals(LINK, attachment(linked(Messages.checkDown(DOWN, "api"), LINK)).get("title_link"));
        assertFalse(attachment(Messages.checkDown(DOWN, "api")).containsKey("title_link"));
    }

    private String slackError(int status, String body, boolean permanent) throws Exception {
        String url = respond(status, null, body);
        Exception e = assertThrows(Exception.class, () -> new SlackAdapter(url, "", "").send(message("s", "b", "", "")));
        assertEquals(permanent, e instanceof PermanentException, "status " + status);
        return e.getMessage();
    }

    @Test
    void slackRefusalsAreFinal() throws Exception {
        for (int status : new int[] {400, 403, 410}) {
            slackError(status, "no_service", true);
        }
        assertEquals("Slack returned status 404: no_service", slackError(404, "no_service\n", true));
        assertEquals("Slack returned status 400", slackError(400, "<html>bad\0request</html>", true));
        for (int status : new int[] {429, 500, 502}) {
            slackError(status, "rollup_error", false);
        }
    }

    @Test
    void errorsKeepWebhookUrlsSecret() throws Exception {
        String url = respond(200, null, "");
        servers.removeFirst().stop(0);
        Exception slack = assertThrows(Exception.class, () -> new SlackAdapter(url + "/secret", "", "").send(message("s", "b", "", "")));
        assertTrue(slack.getMessage().startsWith("Slack request failed: dial tcp ") && !slack.getMessage().contains("secret"),
                slack.getMessage());
        Exception webhook = assertThrows(Exception.class,
                () -> webhook(url + "/secret?token=secret").send(message("s", "b", "", "")));
        assertTrue(webhook.getMessage().startsWith("webhook request failed: dial tcp ") && !webhook.getMessage().contains("secret"),
                webhook.getMessage());
    }

    private static WebhookAdapter webhook(String url) {
        return new WebhookAdapter(url, "", Map.of("X-Custom", "token"), "s3cret");
    }

    @Test
    void webhooksFollowOnlyRedirectsThatMoveThem() throws Exception {
        NotificationMessage msg = message("s", "b", "", "");
        String receiver = respond(200, null, "");
        for (int status : new int[] {302, 303}) {
            webhook(respond(status, receiver + "/echo", "")).send(msg);
        }
        assertEquals(List.of("POST / token true", "POST / token true"), requests);
        requests.clear();
        webhook(respond(307, receiver.replace("127.0.0.1", "localhost") + "/hook", "") + "/a").send(msg);
        assertEquals(List.of("POST /a token true", "POST /hook null false"), requests);
        requests.clear();
        String loop = respond(307, "", "");
        Exception e = assertThrows(Exception.class, () -> webhook(loop + "/hook").send(msg));
        assertEquals("webhook redirected more than 3 times", e.getMessage());
        assertEquals(4, requests.size());
    }

    @Test
    void webhooksFollowAnUpgradeToHttps() throws Exception {
        var from = Url.parse("http://example.com/hook");
        for (int status : new int[] {301, 302, 303, 307, 308}) {
            assertEquals("https://www.example.com/hook", WebhookAdapter.resendTarget(status, from, "https://www.example.com/hook"));
        }
        assertTrue(WebhookAdapter.sameSite("EXAMPLE.com", "example.com"));
        assertFalse(WebhookAdapter.sameSite("evilexample.com", "example.com"));
        assertFalse(WebhookAdapter.sameSite("example.com", "www.example.com"));
    }

    @ParameterizedTest
    @CsvSource({"400, true", "401, true", "403, true", "404, true", "405, true", "410, true", "422, true",
            "408, false", "425, false", "429, false", "500, false", "502, false", "503, false"})
    void aWebhookThatRefusesForGoodIsNotTriedAgain(int status, boolean permanent) throws Exception {
        String url = respond(status, null, "");
        Exception e = assertThrows(Exception.class, () -> webhook(url).send(message("s", "b", "", "")));
        assertEquals("webhook returned status " + status, e.getMessage());
        assertEquals(permanent, e instanceof PermanentException);
    }

    @ParameterizedTest
    @CsvSource({
            "https://api.example.com/, https://example.com/, true",
            "https://example.com/, http://example.com/, true",
            "http://example.com/, http://example.com/, true",
            "http://example.com/, https://example.com/, false",
            "https://other.test/, https://example.com/, false"})
    void credentialsStayWithTheReceiverAndItsEncryption(String target, String origin, boolean trusted) throws Exception {
        assertEquals(trusted, WebhookAdapter.isTrusted(Url.parse(target), Url.parse(origin)));
    }

    private static WebhookAdapter webhookTo(String url, Map<String, String> headers) {
        return new WebhookAdapter(url + "/hook", "", headers, "");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "Host|hooks.example.com|hooks.example.com",
            "host|hooks.example.com|hooks.example.com",
            "Host|\" \thooks.example.com:8443 \t\"|hooks.example.com:8443",
            "Host|[::1]:8443|[::1]:8443",
            "Host|hooks_internal|hooks_internal",
            "Host|münchen.example|xn--mnchen-3ya.example",
            "Host|münchen.example:81|xn--mnchen-3ya.example:81"})
    void webhooksSendTheHostOfTheirHeaders(String header, String value, String sent) throws Exception {
        WebhookAdapter webhook = webhookTo(respond(200, null, ""), Map.of(header, value));
        webhook.validate();
        webhook.send(message("s", "b", "", ""));
        assertEquals(List.of(sent), hosts);
    }

    @Test
    void aBlankHostIsNone() throws Exception {
        String url = respond(200, null, "");
        WebhookAdapter webhook = webhookTo(url, Map.of("Host", " \t "));
        webhook.validate();
        webhook.send(message("s", "b", "", ""));
        assertEquals(List.of(url.substring("http://".length())), hosts);
    }

    @Test
    void aRedirectToAnotherSiteGetsItsOwnHost() throws Exception {
        String elsewhere = respond(200, null, "").replace("127.0.0.1", "localhost");
        webhookTo(respond(307, elsewhere + "/hook", ""), Map.of("Host", "hooks.example.com")).send(message("s", "b", "", ""));
        assertEquals(List.of("hooks.example.com", elsewhere.substring("http://".length())), hosts);
    }

    private void refusesHost(Map<String, String> headers, String reason) throws Exception {
        WebhookAdapter webhook = webhookTo(respond(200, null, ""), headers);
        assertEquals(reason, assertThrows(Adapter.InvalidException.class, webhook::validate, headers::toString).getMessage());
        assertEquals(reason, assertThrows(PermanentException.class, () -> webhook.send(message("s", "b", "", ""))).getMessage());
        assertEquals(List.of(), hosts);
    }

    @Test
    void webhooksRefuseAHostThatCannotBeSent() throws Exception {
        refusesHost(Map.of("Host", "one.example", "host", "two.example"), "specify Host only once in webhook headers");
        for (String bad : List.of("not a host", "hooks.example.com/path", "user@hooks.example.com", "bad\"host", "<bad>", ":8080",
                "hooks.example.com:abc", "hooks.example.com\r\nX-Injected: 1", "\r\n", "[münchen]")) {
            refusesHost(Map.of("Host", bad), "invalid webhook Host header");
        }
    }

    @Test
    void githubIssuesLinkOnceAndStayWithinTheLimits() throws Exception {
        GitHubAdapter github = new GitHubAdapter("t", "acme", "alerts", List.of());
        NotificationMessage down = Messages.checkDown(DOWN, "api");
        assertEquals(down.body(), github.payload(down).get("body"));
        assertEquals(down.body() + "\n\n[View in Traceway](" + LINK + ")", github.payload(linked(down, LINK)).get("body"));
        NotificationMessage seen = message("s", "View details: " + LINK, "", LINK);
        assertEquals(seen.body(), github.payload(seen).get("body"));
        Map<String, Object> cut = github.payload(message("é".repeat(400), "b".repeat(70000), "", ""));
        assertEquals(256, ((String) cut.get("title")).length());
        assertEquals(65536, ((String) cut.get("body")).length());
        // Opens no issue, so nothing is sent.
        github.send(Messages.checkRecovered(UP, "api"));
        assertEquals(": Validation Failed (title too_long)", GitHubAdapter.detail(("{\"message\":\"Validation Failed\","
                + "\"errors\":[{\"resource\":\"Issue\",\"field\":\"title\",\"code\":\"too_long\"}]}").getBytes()));
        assertEquals("", GitHubAdapter.detail("upstream".getBytes()));
    }

    @Test
    void telegramCutsTheBodyNotTheLink() {
        String url = "https://x.example/issues/abc123";
        assertEquals("S\n\nB\n\n" + url, TelegramAdapter.text(message("S", "B", "", url)));
        for (String body : List.of("at some.deeply.nested.frame()\n".repeat(500), "ж".repeat(5000), "\uD83D\uDE00".repeat(5000))) {
            String text = TelegramAdapter.text(message("New error", body, "", url));
            assertEquals(4096, text.codePointCount(0, text.length()));
            assertTrue(text.endsWith("\n\n[truncated]\n\n" + url));
            assertEquals(text, new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
        }
        assertTrue(TelegramAdapter.text(message("", "x".repeat(10000), "", "")).endsWith("[truncated]"));
    }

    @Test
    void pushoverPriorityAndLimits() {
        PushoverAdapter emergency = new PushoverAdapter("u", "a", "", 2, 60, 3600, "", 0, false, "https://example.com/ack");
        Map<String, List<String>> alert = emergency.form(Messages.checkDown(DOWN, "api"));
        assertEquals(List.of("2"), alert.get("priority"));
        assertTrue(alert.keySet().containsAll(List.of("retry", "expire", "callback")));
        assertEquals(List.of(Messages.checkDown(DOWN, "api").body()), alert.get("message"));
        Map<String, List<String>> recovery = emergency.form(Messages.checkRecovered(UP, "api"));
        assertEquals(List.of("0"), recovery.get("priority"));
        assertTrue(Collections.disjoint(recovery.keySet(), List.of("retry", "expire", "callback")));
        Map<String, List<String>> cut = emergency.form(message("ж".repeat(300), "x".repeat(3000), "", ""));
        assertEquals("ж".repeat(249) + "…", cut.get("title").getFirst());
        assertEquals("x".repeat(1023) + "…", cut.get("message").getFirst());
    }

    @Test
    void smsNumbersAndTexts(@TempDir Path dir) throws Exception {
        for (String valid : List.of("+12025550123", "+381641234567", "+4915112345678")) {
            assertDoesNotThrow(() -> new SmsAdapter(SETTINGS, valid).validate());
        }
        for (String bad : List.of("12025550123", "+0123456", "+1", "+1202555012345678901", "+1 202 555 0123", "")) {
            assertThrows(Adapter.InvalidException.class, () -> new SmsAdapter(SETTINGS, bad).validate(), bad);
        }
        String ack = "https://x.example/ack/twk_abc";
        assertEquals("[Traceway CRITICAL] Down Ack: " + ack, SmsAdapter.text(message("Down", "", "critical", ack)));
        assertEquals("[Traceway] " + "x".repeat(109) + "… Ack: " + ack, SmsAdapter.text(message("x".repeat(300), "", "info", ack)));
        assertEquals("[Traceway] " + "ж".repeat(54) + "…", SmsAdapter.text(message("ж".repeat(120), "", "info", "")));
        assertEquals("***0123", SmsAdapter.mask("+12025550123"));
        assertEquals("***", SmsAdapter.mask("+1"));
        TestServer server = new TestServer(dir, Map.of());
        Exception e = assertThrows(Exception.class, () -> new SmsAdapter(server.parts.get(Config.class), "+12025550123").send(message("s", "", "info", "")));
        assertEquals("sms delivery to ***0123 is not configured: no Twilio credentials", e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "400|{\"code\":21211,\"message\":\"Invalid 'To' Phone Number: +12025550123\",\"status\":400}|true",
            "400|{\"code\":21614,\"message\":\"'To' number +12025550123 is not a valid mobile number\"}|true",
            "400|{\"code\":21610,\"message\":\"Attempt to send to unsubscribed recipient\"}|true",
            "400|{\"code\":21610}|true",
            "400|{\"code\":21212,\"message\":\"Invalid 'From' Phone Number\"}|false",
            "400|{\"code\":21408,\"message\":\"Permission to send an SMS has not been enabled for the region\"}|false",
            "400|<html>bad request</html>|false",
            "401|{\"code\":20003,\"message\":\"Authenticate\"}|false",
            "404|{\"code\":21211,\"message\":\"not found\"}|false",
            "502|upstream|false"})
    void onlyANumberThatCannotGetMessagesIsNotTriedAgain(int status, String answer, boolean permanent) {
        Exception e = new SmsAdapter(SETTINGS, "+12025550123").refused(status, answer.getBytes(StandardCharsets.UTF_8));
        assertEquals(permanent, e instanceof PermanentException);
    }

    @Test
    void smsRefusalsMaskTheNumber() {
        byte[] answer = "{\"code\":21211,\"message\":\"Invalid 'To' Phone Number: +12025550123\"}".getBytes(StandardCharsets.UTF_8);
        assertEquals("twilio returned 400 (code 21211): Invalid 'To' Phone Number: ***0123",
                new SmsAdapter(SETTINGS, "+12025550123").refused(400, answer).getMessage());
        assertEquals("twilio returned 502", new SmsAdapter(SETTINGS, "+12025550123").refused(502, "x".getBytes()).getMessage());
    }

    @Test
    void emailRecipients() {
        String ops = "ops@example.com";
        for (String valid : List.of(ops, "Ops Team <" + ops + ">")) {
            assertDoesNotThrow(() -> new EmailAdapter(null, List.of(valid)).validate());
        }
        for (List<String> bad : List.of(List.of("a@example.com, b@example.com"), List.of(ops + "\r\nBcc: x@example.com"),
                List.of("ops.example.com"), List.<String>of(), Collections.nCopies(11, ops))) {
            assertThrows(Adapter.InvalidException.class, () -> new EmailAdapter(null, bad).validate());
        }
    }

    @Test
    void linksCarryTheProjectAndTheWindow() {
        UUID id = UUID.fromString("6c26de62-38ad-41bb-8012-74f212d2b7c1");
        assertEquals("/issues/abc?projectId=" + id, Dispatch.withProjectId("/issues/abc", id));
        assertEquals("/dashboards?preset=60m&projectId=" + id, Dispatch.withProjectId("/dashboards?preset=60m", id));
        for (String kept : List.of("/dashboards?projectId=other", "https://example.com/elsewhere", "")) {
            assertEquals(kept, Dispatch.withProjectId(kept, id));
        }
        assertEquals("/issues/abc", Dispatch.withProjectId("/issues/abc", new UUID(0, 0)));
        java.time.Instant now = java.time.Instant.parse("2026-11-25T05:07:47Z");
        assertEquals("/endpoints?from=2026-11-25T04:57:47Z&to=2026-11-25T05:08:47Z", Messages.endpointTimeRangeUrl(now, 10));
        assertTrue(Messages.endpointTimeRangeUrl(now, 0).contains("from=2026-11-25T04:52:47Z"));
        assertFalse(PolledRules.latencyBreached(Double.NaN, 10000));
        assertFalse(PolledRules.latencyBreached(4709, 10000));
        assertTrue(PolledRules.latencyBreached(10000, 10000));
    }
}
