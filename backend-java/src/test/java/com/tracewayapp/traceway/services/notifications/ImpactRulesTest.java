package com.tracewayapp.traceway.services.notifications;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationRule;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRepository;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(ClosesDatabases.class)
class ImpactRulesTest {
    private TestServer server;

    @BeforeEach
    void start(@TempDir Path dir) throws Exception {
        server = new TestServer(dir, Map.of());
    }

    /** The first evaluation only learns which endpoints are over the line. Another minimum, because reads are cached by it. */
    private NotificationRule watching(int channel) throws Exception {
        NotificationRule rule = server.rule(channel, "impact_score_critical", 0, "{\"minRequests\":10}");
        NotificationRule first = rule.edited(channel, rule.name(), rule.ruleType(), new RawJson("{\"minRequests\":9}"), 0, "");
        assertEquals(List.of(), server.evaluate(first, server.project).messages());
        server.parts.get(EndpointRepository.class).insert(Stream.generate(this::failed).limit(20).toList());
        return rule;
    }

    private Endpoint failed() {
        return new Endpoint(UUID.randomUUID(), server.project, "GET /orders", 1, Instant.now(), 500, 0, "", Map.of(), "", "",
                "", "", "", false, true);
    }

    @Test
    void firesOnceForAnEndpointThatCrossesTheLine() throws Exception {
        NotificationRule rule = watching(server.channel("slack", "{\"webhookUrl\":\"https://hooks.example/x\"}"));
        server.parts.get(Evaluator.class).evaluate();
        assertEquals(1, server.takeQueued().size());
        assertEquals(List.of(), server.evaluate(rule, server.project).messages());
    }

    @Test
    void anAlertThatCouldNotBeSentIsRetried() throws Exception {
        NotificationRule rule = watching(server.channel("escalation", "{\"policyId\":99}"));
        server.parts.get(Evaluator.class).evaluate();
        assertEquals(1, server.evaluate(rule, server.project).messages().size());
    }
}
