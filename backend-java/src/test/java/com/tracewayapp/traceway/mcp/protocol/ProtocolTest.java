package com.tracewayapp.traceway.mcp.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

class ProtocolTest {
    private static Messages.Body read(String body) throws Messages.MalformedException {
        return Messages.read(body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void idsAreTextOrWholeNumbers() throws Exception {
        assertEquals("a", ((Messages.Request) read("{\"jsonrpc\":\"2.0\",\"id\":\"a\",\"method\":\"ping\"}").messages().getFirst()).id());
        assertEquals(1L, ((Messages.Request) read("{\"jsonrpc\":\"2.0\",\"id\":1.7,\"method\":\"ping\"}").messages().getFirst()).id());
        assertTrue(read("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}").messages().getFirst() instanceof Messages.Reply);
        assertTrue(read("[{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}]").batch());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "[]|empty batch",
        "{\"jsonrpc\":\"1.0\",\"method\":\"ping\"}|invalid message version tag \"1.0\"; expected \"2.0\"",
        "{\"jsonrpc\":\"2.0\"}|invalid request",
        "{\"jsonrpc\":\"2.0\",\"id\":true,\"method\":\"ping\"}|parse error: invalid ID type bool",
        "{\"jsonrpc\":\"2.0\",\"id\":{},\"method\":\"ping\"}|parse error: invalid ID type map[string]interface {}",
        "{\"jsonrpc\":\"2.0\",\"id\":1e400,\"method\":\"ping\"}|parse error: invalid numeric ID \"1e400\"",
    })
    void otherMessagesAreRefused(String body, String problem) {
        assertEquals(problem, assertThrows(Messages.MalformedException.class, () -> read(body)).getMessage());
    }

    @Test
    void anIdleSessionEnds() throws Exception {
        Sessions sessions = new Sessions();
        Session idle = new Session(Sessions.newId(), 1, null, Duration.ofMillis(30));
        Session busy = new Session(Sessions.newId(), 1, null, Duration.ofMillis(30));
        sessions.open(idle);
        sessions.open(busy);
        busy.startPost();
        assertNotNull(sessions.find(idle.id));
        Thread.sleep(60);
        assertNull(sessions.find(idle.id));
        assertNotNull(sessions.find(busy.id), "a request under way keeps the session");
        busy.endPost();
        Thread.sleep(60);
        sessions.open(new Session(Sessions.newId(), 1, null, Duration.ofHours(1)));
        assertEquals(1, sessions.size(), "opening a session drops those left behind");
    }

    @Test
    void aRequestIdIsAnsweredOnceAtATime() {
        Session session = new Session("s", 1, null, Duration.ofHours(1));
        assertNull(session.begin(List.of(1L, "a")));
        assertEquals("a", session.begin(List.of(2L, "a")));
        session.end("a");
        assertNull(session.begin(List.of(2L, "a")));
    }

    @ParameterizedTest
    @CsvSource({
        "https://cloud.tracewayapp.com,true", "https://CLOUD.tracewayapp.com/,true", "https://cloud.tracewayapp.com/issues,true",
        "https://tracewayapp.com,false", "https://cloud.tracewayapp.com.evil,false", "https://traceway.example.com,false",
        "http://127.0.0.1:28611,true", "http://127.0.0.1:28612,false", "https://127.0.0.1:28611,false", "'',false",
    })
    void cloudIsKnownByItsAddress(String url, boolean cloud) {
        assertEquals(cloud, CloudInstance.matches(url, "http://127.0.0.1:28611"));
    }
}
