package com.tracewayapp.traceway.web.argument;

import java.lang.reflect.Parameter;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ArgumentsTest {
    private record Hint(Instant recordedAt, String name) {}

    @SuppressWarnings("unused")
    private static void endpoint(@OptionalBody Hint hint, @TimeParam Instant from) {}

    /** Resolved the way Spring does it: by the first resolver that takes the parameter. */
    private static Object resolve(int index, MockHttpServletRequest request) throws Exception {
        MethodParameter parameter = MethodParameter.forParameter(parameters()[index]);
        parameter.initParameterNameDiscovery(new DefaultParameterNameDiscoverer());
        for (HandlerMethodArgumentResolver resolver : List.of(new OptionalBodyResolver(), new TimeParamResolver())) {
            if (resolver.supportsParameter(parameter)) {
                return resolver.resolveArgument(parameter, null, new ServletWebRequest(request), null);
            }
        }
        throw new AssertionError("nothing resolves " + parameter);
    }

    private static Parameter[] parameters() throws NoSuchMethodException {
        return ArgumentsTest.class.getDeclaredMethod("endpoint", Hint.class, Instant.class).getParameters();
    }

    private static Object body(String json) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent(json.getBytes(UTF_8));
        return resolve(0, request);
    }

    private static Object time(String text) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (text != null) {
            request.setParameter("from", text);
        }
        return resolve(1, request);
    }

    @Test
    void anOptionalBodyIsNeverMissing() throws Exception {
        Hint empty = new Hint(null, "");
        for (String unreadable : List.of("", "null", "{", "[]", "{\"recordedAt\": \"yesterday\"}")) {
            assertEquals(empty, body(unreadable), unreadable);
        }
        assertEquals(new Hint(Instant.parse("2026-01-02T03:04:05Z"), "a"),
                body("{\"recordedAt\": \"2026-01-02T03:04:05Z\", \"name\": \"a\"}"));
    }

    @Test
    void aTimeThatIsNoneIsLeftToTheEndpoint() throws Exception {
        assertEquals(Instant.parse("2026-01-02T01:04:05Z"), time("2026-01-02T03:04:05+02:00"));
        assertNull(time(null));
        assertNull(time(""));
        assertNull(time("yesterday"));
    }
}
