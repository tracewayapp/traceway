package com.tracewayapp.traceway.services.sdkconfig;

import com.tracewayapp.traceway.dto.sdkconfig.SdkCaptureRequest;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigPreviewRequest;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigPreviewResponse;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigRuleRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.sdkconfig.SdkConfigRule;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(ClosesDatabases.class)
class SdkConfigServiceTest {
    private static final String CONSOLE_OFF = "{\"schemaVersion\":1,\"signals\":{\"console\":{\"mode\":\"off\"}}}";

    private TestServer server;
    private SdkConfigService rules;
    private SdkCaptureService captures;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        server = new TestServer(directory, Map.of());
        rules = server.parts.get(SdkConfigService.class);
        captures = server.parts.get(SdkCaptureService.class);
        server.db.main().jdbc().sql("UPDATE projects SET framework = 'react'").update();
    }

    private static SdkConfigRuleRequest rule(String name, String expectedUpdatedAt) {
        return new SdkConfigRuleRequest(expectedUpdatedAt, name, null, null, new RawJson(CONSOLE_OFF));
    }

    private static int status(Executable call) {
        return assertThrows(ApiException.class, call).status();
    }

    private List<String> names() {
        return rules.rules(server.project).stream().map(SdkConfigRule::name).toList();
    }

    @Test
    void aNewRuleComesLastAndIsOn() {
        rules.create(server.project, server.alice, rule(" First ", ""));
        SdkConfigRule second = rules.create(server.project, server.alice, rule("Second", ""));
        assertEquals(List.of("First", "Second"), names());
        assertTrue(second.enabled());
        assertEquals(1, second.position());
        assertEquals(422, status(() -> rules.create(server.project, server.alice, rule(" ", ""))));
    }

    @Test
    void anAgentHasToNameTheVersionItEdited() {
        SdkConfigRule rule = rules.create(server.project, server.alice, rule("Mine", ""));
        assertEquals(422, status(() -> rules.update(server.project, rule.id(), true, rule("Agent's", ""))));
        assertEquals(409, status(() -> rules.update(server.project, rule.id(), true, rule("Agent's", "2020-01-01T00:00:00Z"))));
        SdkConfigRule updated = rules.update(server.project, rule.id(), true, rule("Agent's", rule.updatedAt().toString()));
        assertEquals("Agent's", updated.name());
        assertEquals("A member's", rules.update(server.project, rule.id(), false, rule("A member's", "")).name());
        assertEquals(404, status(() -> rules.update(UUID.randomUUID(), rule.id(), false, rule("Other", ""))));
    }

    @Test
    void anOrderNamesEveryRuleOnce() {
        long first = rules.create(server.project, server.alice, rule("First", "")).id();
        long second = rules.create(server.project, server.alice, rule("Second", "")).id();
        assertEquals(422, status(() -> rules.reorder(server.project, List.of(first))));
        assertEquals(422, status(() -> rules.reorder(server.project, List.of(first, first))));
        assertEquals(422, status(() -> rules.reorder(server.project, Arrays.asList(first, null))));
        rules.reorder(server.project, List.of(second, first));
        assertEquals(List.of("Second", "First"), names());
    }

    @Test
    void aPreviewShowsWhatAClientGets() {
        long id = rules.create(server.project, server.alice, rule("Quiet", "")).id();
        SdkConfigPreviewResponse preview = rules.preview(server.project, new SdkConfigPreviewRequest(null, ""));
        assertEquals(List.of(id), preview.matchedRules().stream().map(SdkConfigPreviewResponse.MatchedRule::id).toList());
        assertTrue(preview.settings().toString().contains("\"console\":{\"mode\":\"off\"}"), preview.settings().toString());
        assertEquals(422, status(() -> rules.preview(server.project, new SdkConfigPreviewRequest(null, "no uuid"))));
        server.db.main().jdbc().sql("UPDATE projects SET framework = 'gin'").update();
        assertEquals(403, status(() -> rules.preview(server.project, new SdkConfigPreviewRequest(null, ""))));
    }

    @Test
    void aCaptureRecordsOneTargetUntilItIsCancelled() {
        SdkCaptureRequest.Target user = new SdkCaptureRequest.Target("user", "", " 42 ");
        UUID id = captures.start(server.project, server.alice, new SdkCaptureRequest(user, 5, null, null, "")).id();
        assertEquals("user.id = 42", captures.list(server.project).getFirst().label());
        SdkConfigPreviewRequest them = new SdkConfigPreviewRequest(Map.of("user.id", "42"), "");
        assertEquals(List.of(id.toString()), rules.preview(server.project, them).matchedCaptures());
        captures.cancel(server.project, id);
        assertTrue(rules.preview(server.project, them).matchedCaptures().isEmpty());
        assertFalse(captures.list(server.project).isEmpty());
        assertEquals(422, status(() -> captures.start(server.project, server.alice,
                new SdkCaptureRequest(new SdkCaptureRequest.Target("tenant", "", "42"), 5, null, null, ""))));
        assertEquals(422, status(() -> captures.start(server.project, server.alice,
                new SdkCaptureRequest(user, 0, null, null, ""))));
    }
}
