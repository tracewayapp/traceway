package com.tracewayapp.traceway.services.sdkconfig.opamp;

import com.tracewayapp.traceway.services.sdkconfig.opamp.AgentPoll.Description;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.ArrayValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ClientAttributesTest {
    private static AnyValue text(String value) {
        return AnyValue.newBuilder().setStringValue(value).build();
    }

    private static AnyValue array(AnyValue... items) {
        return AnyValue.newBuilder().setArrayValue(ArrayValue.newBuilder().addAllValues(List.of(items))).build();
    }

    private static KeyValue attribute(String key, AnyValue value) {
        return KeyValue.newBuilder().setKey(key).setValue(value).build();
    }

    private static List<KeyValue> numbered(int count, String value) {
        return IntStream.range(0, count).mapToObj(i -> attribute("attribute." + i, text(value))).toList();
    }

    @Test
    void identifyingAttributesWinAtTheLimit() {
        Map<String, String> attributes = ClientAttributes.of(new Description(
                List.of(attribute("attribute.0", text("identifying")), attribute("service.instance.id", text("device-1"))),
                numbered(ClientAttributes.MAX_ATTRIBUTES, "other")));
        assertEquals("identifying", attributes.get("attribute.0"));
        assertEquals("device-1", attributes.get("service.instance.id"));
        assertEquals(ClientAttributes.MAX_ATTRIBUTES, attributes.size());
        assertFalse(attributes.containsKey("attribute." + (ClientAttributes.MAX_ATTRIBUTES - 1)));
    }

    @Test
    void identifyingAttributesFillTheLimitFirst() {
        Map<String, String> attributes = ClientAttributes.of(new Description(
                numbered(ClientAttributes.MAX_ATTRIBUTES + 5, "identifying"), List.of(attribute("browser.name", text("Chrome")))));
        assertEquals(ClientAttributes.MAX_ATTRIBUTES, attributes.size());
        assertFalse(attributes.containsKey("browser.name"));
    }

    @Test
    void scalarsAreMatchedAsText() {
        Map<String, String> attributes = ClientAttributes.of(new Description(List.of(
                attribute("whole", AnyValue.newBuilder().setIntValue(-7).build()),
                attribute("flag", AnyValue.newBuilder().setBoolValue(true).build()),
                attribute("ratio", AnyValue.newBuilder().setDoubleValue(0.5).build()),
                attribute("large", AnyValue.newBuilder().setDoubleValue(1e21).build()),
                attribute("missing", AnyValue.getDefaultInstance()),
                attribute("long", text("x".repeat(ClientAttributes.MAX_VALUE_BYTES + 1)))), List.of()));
        assertEquals(Map.of("whole", "-7", "flag", "true", "ratio", "0.5", "large", "1e+21"), attributes);
    }

    @Test
    void arraysAreMatchedAsJsonOfTheirScalars() {
        Map<String, String> attributes = ClientAttributes.of(new Description(List.of(
                attribute("brands", array(text("Chromium"), text("Google \"Chrome\""), AnyValue.newBuilder().setIntValue(7).build())),
                attribute("nested", array(text("a"), array(text("b")))),
                attribute("long", array(text("x".repeat(ClientAttributes.MAX_VALUE_BYTES))))), List.of()));
        assertEquals(Map.of("brands", "[\"Chromium\",\"Google \\\"Chrome\\\"\",\"7\"]", "nested", "[\"a\"]"), attributes);
    }

    @Test
    void deepAndWideArraysStayBounded() {
        AnyValue deep = text("\"\\");
        for (int i = 0; i < 24; i++) {
            deep = array(text("a"), deep);
        }
        List<AnyValue> quotes = new ArrayList<>(Collections.nCopies(10_000, text("\"")));
        AnyValue wide = AnyValue.newBuilder().setArrayValue(ArrayValue.newBuilder().addAllValues(quotes)).build();
        assertEquals(Map.of("deep", "[\"a\"]"),
                ClientAttributes.of(new Description(List.of(), List.of(attribute("deep", deep), attribute("wide", wide)))));
    }
}
