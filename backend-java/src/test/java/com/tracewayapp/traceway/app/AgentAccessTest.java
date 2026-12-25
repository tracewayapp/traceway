package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.security.AgentAccess;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What agents may reach is a decision about security, so it must not drift apart from the Go server's by accident. */
class AgentAccessTest {
    private static final Path GO = Path.of("../backend/app/middleware/agent_routes.go");
    private static final Pattern ROUTE = Pattern.compile("(?m)^\\t\"([A-Z]+ /[^\"]+)\":\\s+agent(Read|Write)");

    @Test
    void agentsReachTheSameRoutesAsOnTheGoServer() throws IOException {
        Map<String, String> expected = new TreeMap<>();
        ROUTE.matcher(Files.readString(GO)).results().forEach(route -> expected.put(route.group(1), route.group(2)));

        Map<String, String> open = new TreeMap<>();
        Parts parts = Parts.of(new Config(Storage.SQLITE, _ -> ""), Db.of(Storage.SQLITE, null, null, null));
        for (Parts.Endpoint endpoint : parts.endpoints()) {
            AgentAccess access = endpoint.method().getAnnotation(AgentAccess.class);
            if (access != null) {
                endpoint.routes().forEach(route -> open.put(route, access.write() ? "Write" : "Read"));
            }
        }
        assertEquals(expected, open);
    }
}
