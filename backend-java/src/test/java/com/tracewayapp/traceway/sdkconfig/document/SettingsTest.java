package com.tracewayapp.traceway.sdkconfig.document;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

/** The tables of {@code sdkconfig_test.go} on the settings document. */
class SettingsTest {
    static Settings settings(String json) {
        try {
            return Settings.parse(new RawJson(json));
        } catch (InvalidDocumentException e) {
            throw new AssertionError(json, e);
        }
    }

    static String refusal(String json) {
        return assertThrows(InvalidDocumentException.class, () -> Settings.parse(new RawJson(json)), json).getMessage();
    }

    private static String trigger(String steps, String actions) {
        return "{\"triggers\":[{\"id\":\"t\",\"steps\":[" + steps + "],\"actions\":[" + actions + "]}]}";
    }

    private static final String FLUSH = "{\"type\":\"flush\",\"lookbackSeconds\":5}";
    private static final String CAPTURE = "{\"type\":\"capture\",\"replay\":true,\"durationSeconds\":30}";

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"signals\":{\"errors\":{\"mode\":\"stream\",\"loud\":true}}}",
        "{\"signals\":{\"console\":{\"mode\":\"sometimes\"}}}",
        "{\"replay\":{\"sessionSampleRate\":1.5}}",
        "{\"replay\":{\"captureMode\":\"screenshots\"}}",
        "{\"replay\":{\"images\":\"cellular\"}}",
        "{\"sessions\":{\"baselineSampleRate\":1.1}}",
        "{\"sessions\":{\"baselineSampleRate\":-0.1}}",
        "{\"signals\":{\"console\":{\"minSeverity\":\"chatty\"}}}",
        "{\"schemaVersion\":2}",
        "{\"captures\":[{\"id\":\"c\",\"until\":\"2026-01-01T00:00:00Z\"}]}",
        "{\"limits\":{\"replay\":\"off\"}}",
        "{\"buffer\":{\"maxBytes\":999999999999}}",
        "{\"triggers\":[{\"id\":\"t\",\"steps\":[{\"match\":{\"key\":\"x\",\"op\":\"exists\"}}]}]}",
        "{\"triggers\":[{\"id\":\"t\",\"enabled\":false},{\"id\":\"t\",\"enabled\":true}]}",
        "{\"metrics\":{\"sampleRate\":0.0001}}",
        "{\"metrics\":{\"sampleRate\":1.5}}",
        "{\"metrics\":{\"flushSeconds\":5}}",
        "{\"metrics\":{\"flushSeconds\":7200}}",
        "{\"metrics\":{\"buckets\":8}}"})
    void refusesInvalidDocuments(String json) {
        refusal(json);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"match\":{\"key\":\"x\",\"op\":\"like\",\"value\":\"y\"}}",
        "{\"match\":{\"key\":\"x\",\"op\":\"eq\",\"value\":\"y\",\"all\":[]}}",
        "{\"match\":{\"all\":[]}}",
        "{\"match\":{\"not\":{\"any\":[]}}}",
        "{\"match\":{\"op\":\"bogus\"}}",
        "{\"match\":{\"key\":\"x\",\"op\":\"in\",\"values\":[null]}}",
        "{\"match\":{\"key\":\"body\",\"op\":\"regex\",\"value\":\"x+\"}}",
        "{\"match\":{\"key\":\"body\",\"op\":\"starts_with\",\"value\":\"x\"},\"count\":0}",
        "{\"match\":{\"key\":\"body\",\"op\":\"glob\",\"value\":\"x*\"},\"periodSeconds\":60}"})
    void refusesInvalidSteps(String step) {
        refusal(trigger(step, FLUSH));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"type\":\"flush\"}",
        "{\"type\":\"capture\"}",
        "{\"type\":\"stream\",\"durationSeconds\":5,\"signals\":[\"everything\"]}"})
    void refusesInvalidActions(String action) {
        refusal(trigger("{\"match\":{\"key\":\"x\",\"op\":\"exists\"}}", action));
    }

    @Test
    void refusesAnOversizedDocument() {
        assertEquals("settings must be at most 16384 bytes", refusal(" ".repeat(Settings.MAX_DOCUMENT_BYTES + 1)));
    }

    @Test
    void namesTheFirstProblemInGoWords() {
        String invalid = "settings are not a valid document: json: ";
        assertEquals(invalid + "unknown field \"zzz\"", refusal("{\"zzz\":1,\"enabled\":\"x\"}"));
        assertEquals(invalid + "cannot unmarshal string into Go struct field Settings.enabled of type bool",
                refusal("{\"enabled\":\"x\",\"zzz\":1}"));
        assertEquals(invalid + "cannot unmarshal string into Settings.triggers.0 of type sdkconfig.Trigger",
                refusal("{\"triggers\":[\"x\"]}"));
        assertEquals(invalid + "cannot unmarshal number 1.5 into Go struct field Settings.buffer.maxBytes of type int64",
                refusal("{\"buffer\":{\"maxBytes\":1.5}}"));
        assertEquals(invalid + "cannot unmarshal string into Go value of type sdkconfig.Settings", refusal("\"x\""));
        assertEquals(invalid + "cannot unmarshal object into Go struct field Settings.triggers of type []sdkconfig.Trigger",
                refusal("{\"triggers\":{}}"));
        assertEquals("triggers[0]: steps[0].match: matcher lists cannot contain null",
                refusal(trigger("{\"match\":{\"all\":[null]}}", FLUSH)));
        assertEquals("metrics.sampleRate must be 0 or between 0.001 and 1", refusal("{\"metrics\":{\"sampleRate\":0.0001}}"));
        assertEquals("replay.images must be off, wifi or always", refusal("{\"replay\":{\"images\":\"metered\"}}"));
    }

    @Test
    void decodesARepeatedNameIntoWhatTheFirstOneLeft() {
        assertEquals("{\"schemaVersion\":1,\"signals\":{\"errors\":{\"mode\":\"off\"},\"console\":{\"mode\":\"off\"}}}",
                settings("{\"SIGNALS\":{\"console\":{\"mode\":\"off\"}},\"signals\":{\"errors\":{\"mode\":\"off\"}},"
                        + "\"triggers\":[],\"sessions\":null}").toJson().text());
    }

    @Test
    void allowsAZeroMetricsSampleRate() {
        assertEquals(0, settings("{\"schemaVersion\":1,\"metrics\":{\"sampleRate\":0}}").metrics().sampleRate());
        settings("{\"schemaVersion\":1,\"metrics\":{\"sampleRate\":0.001}}");
    }

    @Test
    void acceptsALogLineTrigger() {
        Trigger trigger = settings(trigger("{\"match\":{\"all\":[{\"key\":\"event.name\",\"op\":\"eq\",\"value\":\"browser.console\"},"
                + "{\"key\":\"body\",\"op\":\"glob\",\"value\":\"*payment failed*\"}]},\"count\":5,\"periodSeconds\":60}",
                "{\"type\":\"capture\",\"durationSeconds\":1800,\"lookbackSeconds\":120,\"replay\":true}")).triggers().getFirst();
        assertEquals(5, trigger.steps().getFirst().count());
        assertEquals("capture", trigger.actions().getFirst().type());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"type\":\"hover\",\"value\":\"#menu .item\"}",
        "{\"type\":\"navigation\",\"value\":\"/users/{id}\"}",
        "{\"type\":\"log\",\"value\":\"ready\",\"mode\":\"contains\"}",
        "{\"type\":\"click\",\"value\":\"[data-step=\\\"2\\\"]\"}",
        "{\"type\":\"click\",\"value\":\"button[data-kind=primary].-wide\"}"})
    void acceptsBrowserEvents(String event) {
        settings(trigger("{\"match\":{\"event\":" + event + "}}", CAPTURE));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"type\":\"navigation\",\"value\":\"/users/{id}/?token=x\"}",
        "{\"type\":\"navigation\",\"value\":\"/users/a{id}\"}",
        "{\"type\":\"log\",\"value\":\"\"}",
        "{\"type\":\"tap\",\"value\":\"x\"}",
        "{\"type\":\"hover\",\"value\":\"#a\"},\"key\":\"body\",\"op\":\"exists\""})
    void refusesBrowserEvents(String event) {
        refusal(trigger("{\"match\":{\"event\":" + event + "}}", CAPTURE));
    }

    private static String click(String selector) {
        return trigger("{\"match\":{\"event\":{\"type\":\"click\",\"value\":" + GoJson.encodeString(selector) + "}}}", CAPTURE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"#cart MaterialButton", "MaterialButton#pay", "[type=\"com.x.Pay\"]", "UIButton[label=\"Delete\"]",
        "ElevatedButton[text^=\"Yes\"]", "[identifier=\"order.42\"]", "[key=\"42\"]", ".button",
        "#checkout-form > TextField + ElevatedButton", "ListView ~ FloatingActionButton", "IconButton[label$=\"cart\"]",
        "*[text*=\"Pay\"]", " a  "})
    void acceptsAppSelectors(String selector) {
        settings(click(selector));
    }

    @ParameterizedTest
    @ValueSource(strings = {"#order.42", "#42", "_PrivateButton", "[text=\"Total: 5\"]", "ElevatedButton, TextButton", "[key=42]",
        "Shop.CheckoutButton<Int>", ":has(*)", "[broken", "[data-step=2]", ".-1"})
    void refusesSelectorsTheSdkCannotMatch(String selector) {
        refusal(click(selector));
    }

    @Test
    void keepsAnEmptySignalSelection() {
        String stored = settings(trigger("{\"match\":{\"key\":\"event.name\",\"op\":\"eq\",\"value\":\"exception\"}}",
                "{\"type\":\"flush\",\"lookbackSeconds\":30,\"signals\":[],\"replay\":true},{\"type\":\"emit\",\"eventName\":\"x\"}"))
                .toJson().text();
        assertTrue(stored.contains("\"actions\":[{\"type\":\"flush\",\"lookbackSeconds\":30,\"signals\":[],\"replay\":true},"
                + "{\"type\":\"emit\",\"eventName\":\"x\"}]"), stored);
        assertEquals(stored, settings(stored).toJson().text());
    }

    @Test
    void rendersTheSameBytesForTheSameSettings() {
        Settings settings = settings("{\"triggers\":[{\"id\":\"t\",\"steps\":[{\"match\":{\"all\":[{\"key\":\"event.name\",\"op\":\"eq\","
                + "\"value\":\"exception\"}]}}],\"actions\":[{\"type\":\"emit\",\"eventName\":\"x\",\"attributes\":{\"b\":\"2\",\"a\":\"1\"}}]}],"
                + "\"signals\":{\"errors\":{\"mode\":\"buffer\"}}}");
        RenderedSettings rendered = RenderedSettings.of(settings);
        String body = new String(rendered.body());
        assertEquals("{\"schemaVersion\":1,\"signals\":{\"errors\":{\"mode\":\"buffer\"}},\"triggers\":[{\"id\":\"t\",\"steps\":[{\"match\":"
                + "{\"all\":[{\"key\":\"event.name\",\"op\":\"eq\",\"value\":\"exception\"}]}}],\"actions\":[{\"type\":\"emit\","
                + "\"eventName\":\"x\",\"attributes\":{\"a\":\"1\",\"b\":\"2\"}}]}]}", body);
        assertEquals(rendered.hexHash(), RenderedSettings.of(settings(body)).hexHash());
        assertEquals("{\"schemaVersion\":1}", new String(RenderedSettings.of(Settings.EMPTY).body()));
    }

    @Test
    void switchesOffWhatThePlanDrops() {
        Settings limited = settings("{\"signals\":{\"errors\":{\"mode\":\"stream\"},\"console\":{\"mode\":\"stream\"}},"
                + "\"replay\":{\"mode\":\"stream\"}}").limitedTo(false, true, false);
        assertEquals("{\"schemaVersion\":1,\"signals\":{\"errors\":{\"mode\":\"off\"},\"messages\":{\"mode\":\"off\"},"
                + "\"console\":{\"mode\":\"stream\"}},\"replay\":{\"mode\":\"off\"},"
                + "\"limits\":{\"signals\":{\"errors\":\"off\",\"messages\":\"off\"},\"replay\":\"off\"}}", limited.toJson().text());

        Settings kept = settings("{\"metrics\":{\"enabled\":true}}").limitedTo(false, true, true);
        assertTrue(kept.metrics().enabled());
        assertNull(kept.limits().metrics());

        Settings noData = settings("{\"metrics\":{\"enabled\":true,\"flushSeconds\":60},\"signals\":{\"longTasks\":{\"mode\":\"stream\"}}}")
                .limitedTo(true, false, true);
        assertEquals("{\"enabled\":false,\"flushSeconds\":60}", GoJson.encodeString(noData.metrics()));
        assertEquals(Mode.OFF, noData.limits().metrics());
        assertEquals(Mode.OFF, noData.signals().longTasks().mode());
        assertEquals(List.of("console", "custom", "longTasks", "navigation", "network", "resourceTiming", "routeTiming",
                "userActions", "webVitals"), List.copyOf(noData.limits().signals().keySet()));
    }

    @Test
    void overlaysOnlyTheFieldsThatAreSet() {
        assertEquals("{\"enabled\":true,\"baselineSampleRate\":0}", GoJson.encodeString(
                settings("{\"sessions\":{\"enabled\":true,\"baselineSampleRate\":0.01}}")
                        .overlaidWith(settings("{\"sessions\":{\"baselineSampleRate\":0}}")).sessions()));
        assertEquals("{\"enabled\":true,\"sampleRate\":0.1,\"flushSeconds\":120}", GoJson.encodeString(
                settings("{\"metrics\":{\"sampleRate\":0.5,\"flushSeconds\":120}}")
                        .overlaidWith(settings("{\"metrics\":{\"enabled\":true,\"sampleRate\":0.1}}")).metrics()));
    }

    @Test
    void patchesATriggerByItsId() {
        Settings base = settings(trigger("{\"match\":{\"key\":\"x\",\"op\":\"exists\"}}", FLUSH));
        Trigger patched = base.overlaidWith(settings("{\"triggers\":[{\"id\":\"t\",\"enabled\":false},{\"id\":\"u\"}]}")).triggers().getFirst();
        assertEquals(false, patched.enabled());
        assertEquals(1, patched.steps().size());
        assertNull(base.triggers().getFirst().enabled());
    }
}
