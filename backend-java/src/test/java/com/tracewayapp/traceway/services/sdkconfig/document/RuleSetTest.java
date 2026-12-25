package com.tracewayapp.traceway.services.sdkconfig.document;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.RawJson;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static com.tracewayapp.traceway.services.sdkconfig.document.SettingsTest.settings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The tables of {@code sdkconfig_test.go} on targeting and evaluation. */
class RuleSetTest {
    private static final byte[] SOMEONE = uid(UUID.fromString("0195f2a0-0000-7000-8000-000000000001"));
    private static final Instant NOW = Instant.parse("2026-11-01T12:00:00Z");

    private static byte[] uid(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }

    private static Conditions conditions(String json) {
        try {
            return Conditions.parse(new RawJson(json));
        } catch (InvalidDocumentException e) {
            throw new AssertionError(json, e);
        }
    }

    private static Conditions one(String condition) {
        return conditions("{\"all\":[" + condition + "]}");
    }

    private static Settings evaluate(RuleSet rules, Map<String, String> attributes) {
        return rules.evaluate(attributes, SOMEONE, NOW).settings();
    }

    @Test
    void laysMatchingRulesInOrder() {
        RuleSet rules = new RuleSet(List.of(
                new Rule("all", Conditions.NONE, settings("{\"signals\":{\"network\":{\"mode\":\"stream\",\"sampleRate\":0.5}},"
                        + "\"triggers\":[{\"id\":\"default-exception\",\"enabled\":false}]}")),
                new Rule("old-chrome", conditions("{\"all\":[{\"key\":\"browser.name\",\"op\":\"eq\",\"value\":\"Chrome\"},"
                        + "{\"key\":\"browser.version\",\"op\":\"version\",\"value\":\"<120\"}]}"),
                        settings("{\"signals\":{\"network\":{\"mode\":\"off\"}},\"replay\":{\"mode\":\"stream\"}}")),
                new Rule("release", one("{\"key\":\"service.version\",\"op\":\"in\",\"values\":[\"2.3.1\",\"2.3.2\"]}"),
                        settings("{\"signals\":{\"console\":{\"mode\":\"stream\",\"minSeverity\":\"warn\"}}}"))), List.of());

        Evaluation chrome = rules.evaluate(Map.of("browser.name", "Chrome", "browser.version", "119.0.6045.105",
                "service.version", "2.3.1"), SOMEONE, NOW);
        assertEquals(List.of("all", "old-chrome", "release"), chrome.matchedRules());
        assertEquals("{\"schemaVersion\":1,\"signals\":{\"network\":{\"mode\":\"off\",\"sampleRate\":0.5},"
                + "\"console\":{\"mode\":\"stream\",\"minSeverity\":\"warn\"}},\"replay\":{\"mode\":\"stream\"},"
                + "\"triggers\":[{\"id\":\"default-exception\",\"enabled\":false}]}", chrome.settings().toJson().text());

        Evaluation firefox = rules.evaluate(Map.of("browser.name", "Firefox", "service.version", "1.0.0"), SOMEONE, NOW);
        assertEquals(List.of("all"), firefox.matchedRules());
        assertEquals(Mode.STREAM, firefox.settings().signals().network().mode());
    }

    @Test
    void laterRulesReplaceReplayFieldsTheySet() {
        RuleSet rules = new RuleSet(List.of(
                new Rule("everyone", Conditions.NONE,
                        settings("{\"replay\":{\"mode\":\"buffer\",\"maskAllInputs\":true,\"captureMode\":\"video\",\"images\":\"wifi\"}}")),
                new Rule("linux", one("{\"key\":\"os.type\",\"op\":\"eq\",\"value\":\"linux\"}"),
                        settings("{\"replay\":{\"captureMode\":\"wireframe\",\"images\":\"always\"}}")),
                new Rule("beta", one("{\"key\":\"service.version\",\"op\":\"version\",\"value\":\">=3\"}"),
                        settings("{\"replay\":{\"mode\":\"stream\",\"maskAllInputs\":false}}"))), List.of());
        assertEquals("{\"mode\":\"stream\",\"maskAllInputs\":false,\"captureMode\":\"wireframe\",\"images\":\"always\"}",
                Json.encodeString(evaluate(rules, Map.of("os.type", "linux", "service.version", "3.1.0")).replay()));
        assertEquals("video", evaluate(rules, Map.of("os.type", "android")).replay().captureMode());
        assertNull(settings("{\"replay\":{\"mode\":\"stream\"}}").replay().images());
    }

    @Test
    void rolloutIsStickyAndProportional() {
        Conditions tenth = conditions("{\"rollout\":{\"percent\":10}}");
        Conditions wider = conditions("{\"rollout\":{\"percent\":30}}");
        int in = 0;
        for (int i = 0; i < 100_000; i++) {
            byte[] client = uid(UUID.randomUUID());
            if (tenth.match(Map.of(), client, "rule-a")) {
                in++;
                assertTrue(wider.match(Map.of(), client, "rule-a"));
            }
        }
        assertTrue(in > 9500 && in < 10500, "matched " + in);
        assertFalse(conditions("{\"rollout\":{\"percent\":100,\"by\":\"user.id\"}}").match(Map.of(), new byte[16], "r"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{\"key\":\"service.version\",\"op\":\"version\",\"value\":\">=2.9 <3\"}|true",
        "{\"key\":\"service.version\",\"op\":\"version\",\"value\":\">2.10\"}|false",
        "{\"key\":\"plan\",\"op\":\"neq\",\"value\":\"free\"}|true",
        "{\"key\":\"missing\",\"op\":\"neq\",\"value\":\"x\"}|true",
        "{\"key\":\"plan\",\"op\":\"not_in\",\"values\":[\"free\",\"trial\"]}|true",
        "{\"key\":\"user.id\",\"op\":\"contains\",\"value\":\"u-\"}|true",
        "{\"key\":\"seats\",\"op\":\"gte\",\"value\":10}|true",
        "{\"key\":\"seats\",\"op\":\"eq\",\"value\":12}|true",
        "{\"key\":\"missing\",\"op\":\"exists\"}|false",
        "{\"key\":\"missing\",\"op\":\"not_exists\"}|true",
        "{\"key\":\"browser.name\",\"op\":\"starts_with\",\"value\":\"Chrome\"}|true",
        "{\"key\":\"browser.name\",\"op\":\"glob\",\"value\":\"*mobile\"}|true",
        "{\"key\":\"user.id\",\"op\":\"icontains\",\"value\":\"@acme.\"}|true",
        "{\"key\":\"user.id\",\"op\":\"contains\",\"value\":\"@acme.\"}|false"})
    void operators(String condition, boolean expected) {
        Map<String, String> attributes = Map.of("service.version", "2.10.0", "user.id", "u-7Jane@Acme.test", "plan", "pro",
                "seats", "12", "browser.name", "Chrome Mobile");
        assertEquals(expected, one(condition).match(attributes, new byte[16], "r"));
    }

    @Test
    void numericComparisonsHoldNumbers() {
        Conditions typed = conditions("{\"all\":[{\"key\":\"screen.width\",\"op\":\"gte\",\"value\":\"120\"},"
                + "{\"key\":\"seats\",\"op\":\"lt\",\"value\":\" 1.50 \"}]}");
        assertEquals("{\"all\":[{\"key\":\"screen.width\",\"op\":\"gte\",\"value\":120},{\"key\":\"seats\",\"op\":\"lt\",\"value\":1.5}]}",
                typed.toJson().text());
        assertTrue(typed.match(Map.of("screen.width", "130", "seats", "1"), new byte[16], "r"));
        assertFalse(typed.match(Map.of("screen.width", "100", "seats", "1"), new byte[16], "r"));

        Conditions others = conditions("{\"all\":[{\"key\":\"build\",\"op\":\"eq\",\"value\":\"0120\"},"
                + "{\"key\":\"build\",\"op\":\"contains\",\"value\":\"12\"}]}");
        assertEquals(List.of("0120", "12"), others.all().stream().map(Condition::value).toList());
        assertTrue(others.match(Map.of("build", "0120"), new byte[16], "r"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"wide\"", "\"\"", "true", "\"NaN\"", "\"Inf\"", "\"1e400\"", "\"0x10\""})
    void numericComparisonsNeedANumber(String value) {
        assertEquals("conditions[0]: lte needs a number", assertThrows(InvalidDocumentException.class, () -> Conditions.parse(
                new RawJson("{\"all\":[{\"key\":\"w\",\"op\":\"lte\",\"value\":" + value + "}]}"))).getMessage());
    }

    @Test
    void addsActiveCapturesForTheirClients() {
        CaptureActions lookback = new CaptureActions(600.0, List.of("*"), true);
        RuleSet rules = new RuleSet(List.of(), List.of(
                new ActiveCapture("c-device", one("{\"key\":\"service.instance.id\",\"op\":\"eq\",\"value\":\"dev-1\"}"),
                        NOW.plusSeconds(3600), lookback),
                new ActiveCapture("c-expired", Conditions.NONE, NOW.minusSeconds(1), lookback)));
        Evaluation device = rules.evaluate(Map.of("service.instance.id", "dev-1"), new byte[16], NOW);
        assertEquals("{\"schemaVersion\":1,\"captures\":[{\"id\":\"c-device\",\"until\":\"2026-11-01T13:00:00Z\","
                + "\"lookbackSeconds\":600,\"signals\":[\"*\"],\"replay\":true}]}", device.settings().toJson().text());
        assertEquals(60, device.heartbeatSeconds(300));
        Evaluation other = rules.evaluate(Map.of("service.instance.id", "dev-2"), new byte[16], NOW);
        assertEquals("{\"schemaVersion\":1}", other.settings().toJson().text());
        assertEquals(300, other.heartbeatSeconds(300));
    }

    @ParameterizedTest
    @CsvSource({"Payment FAILED for order 1042,payment failed*,true", "payment failed for order 1042,*order ????,true",
        "payment failed for order 1042,*order ???,false", "abc,a*b*c*,true", "abc,a*d,false", "'',*,true"})
    void globs(String value, String pattern, boolean expected) {
        assertEquals(expected, Glob.matches(value, pattern));
    }
}
