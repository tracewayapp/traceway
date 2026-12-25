package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.dto.accounts.CreateTokenRequest;
import com.tracewayapp.traceway.dto.accounts.CreatedTokenResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.repositories.transactional.PersonalAccessTokenRepository;
import com.tracewayapp.traceway.security.BearerIdentity;
import com.tracewayapp.traceway.security.Scopes;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(ClosesDatabases.class)
class PersonalAccessTokenServiceTest {
    private PersonalAccessTokenService tokens;
    private PersonalAccessTokenRepository stored;
    private BearerIdentity alice;
    private BearerIdentity agent;
    private int bob;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        TestServer server = new TestServer(directory, Map.of());
        tokens = server.parts.get(PersonalAccessTokenService.class);
        stored = server.parts.get(PersonalAccessTokenRepository.class);
        alice = new BearerIdentity(server.alice, "alice@example.com", null, "", BearerIdentity.SESSION, "");
        agent = new BearerIdentity(server.alice, "alice@example.com", null, Scopes.WRITE, BearerIdentity.PAT, "1");
        bob = server.bob;
    }

    private void refused(int status, BearerIdentity caller, String name, Integer days, String scope) {
        assertEquals(status, assertThrows(ApiException.class,
                () -> tokens.create(caller, new CreateTokenRequest(name, days, scope))).status());
    }

    @Test
    void aTokenWorksUntilItIsRevoked() {
        CreatedTokenResponse created = tokens.create(alice, new CreateTokenRequest(" CI ", null, ""));
        assertTrue(created.token().startsWith("twp_") && created.token().startsWith(created.prefix()), created.toString());
        assertEquals("CI", created.name());
        assertEquals(alice.userId(), stored.findActiveByToken(created.token()).orElseThrow().userId());
        assertEquals(created.id(), tokens.list(alice.userId()).getFirst().id());

        assertEquals(404, assertThrows(ApiException.class, () -> tokens.revoke(bob, created.id())).status());
        tokens.revoke(alice.userId(), created.id());
        assertTrue(stored.findActiveByToken(created.token()).isEmpty());
        assertTrue(tokens.list(alice.userId()).isEmpty());
        assertThrows(ApiException.class, () -> tokens.revoke(alice.userId(), created.id()));
    }

    @Test
    void onlyAPersonMakesWriteTokensAndForAtMostNinetyDays() {
        CreatedTokenResponse created = tokens.create(alice, new CreateTokenRequest("Deploy", 90, "write"));
        assertTrue(created.token().startsWith("tww_"));
        assertEquals(Scopes.WRITE, created.scope());
        refused(422, alice, "Deploy", null, "write");
        refused(422, alice, "Deploy", 91, "write");
        refused(403, agent, "Deploy", 30, "write");
        assertEquals(Scopes.READ, tokens.create(agent, new CreateTokenRequest("Report", 365, "read")).scope());
    }

    @Test
    void refusesWhatATokenCannotBe() {
        refused(422, alice, "  ", null, "");
        refused(422, alice, "x".repeat(101), null, "");
        refused(422, alice, "CI", 0, "");
        refused(422, alice, "CI", 3651, "");
        refused(422, alice, "CI", null, "admin");
        assertTrue(tokens.list(alice.userId()).isEmpty());
    }
}
