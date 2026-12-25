package com.tracewayapp.traceway.services.sso;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who gets in through an identity provider, on a server that has an organization already. */
@ExtendWith(ClosesDatabases.class)
class SsoSignInTest {
    private record TestProvider(String name, boolean vouches) implements SsoProvider {
        @Override
        public String authorizationUrl(String state) {
            return "https://id.example/login?state=" + state;
        }

        @Override
        public SsoUser fetchUser(Map<String, String> callback) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean vouchesForEmail(SsoUser user) {
            return vouches;
        }
    }

    @TempDir
    private Path directory;

    private Parts server(Map<String, String> environment) throws Exception {
        return new TestServer(directory, environment).parts;
    }

    private static SsoUser person(String email, Map<String, Object> claims) {
        return new SsoUser("id-of-" + email, email, "Someone", "", "", claims);
    }

    @Test
    void aStrangerNeedsAnInvitation() throws Exception {
        SsoAccounts accounts = server(Map.of()).get(SsoAccounts.class);
        assertEquals(Optional.empty(), accounts.signIn(new TestProvider("github", true), person("new@example.com", Map.of())));
    }

    @Test
    void anAccountIsFoundByItsAddressOnceAndThenByTheProvidersId() throws Exception {
        Parts parts = server(Map.of());
        SsoAccounts accounts = parts.get(SsoAccounts.class);
        SsoProvider github = new TestProvider("github", true);
        SsoAccounts.Login first = accounts.signIn(github, person("ALICE@example.com", Map.of())).orElseThrow();
        assertFalse(first.needsSetup());
        SsoUser moved = new SsoUser("id-of-ALICE@example.com", "other@example.com", "", "", "", Map.of());
        assertEquals(first.user().id(), accounts.signIn(github, moved).orElseThrow().user().id());
        assertNull(parts.get(UserRepository.class).findById(first.user().id()).orElseThrow().emailVerifiedAt(),
                "whoever registered the address may still know a password");
    }

    @Test
    void oidcCanCreateAccountsWithTheMappedRole() throws Exception {
        Parts parts = server(Map.of("OIDC_AUTO_CREATE_USERS", "true", "OIDC_ROLE_CLAIM", "groups",
                "OIDC_ROLE_MAP", "{\"ops\":\"admin\"}"));
        SsoAccounts.Login login = parts.get(SsoAccounts.class)
                .signIn(new TestProvider("oidc", true), person("new@example.com", Map.of("groups", "ops"))).orElseThrow();
        assertFalse(login.needsSetup());
        assertEquals("admin", parts.get(OrganizationRepository.class).findByUserIdWithRoles(login.user().id()).getFirst().role());
        assertNotNull(parts.get(UserRepository.class).findById(login.user().id()).orElseThrow().emailVerifiedAt());
    }

    @Test
    void aStateIsExpectedOnce() throws Exception {
        SsoSessions sessions = server(Map.of()).get(SsoSessions.class);
        String cookie = sessions.remember(sessions.remember("", "github", "https://a.example/?state=one"),
                "google", "https://b.example/login?client_id=a&state=two%3D%3D");
        assertEquals(Optional.empty(), sessions.take(cookie, "oidc"));
        assertEquals(Optional.of("two=="), sessions.take(cookie, "google"));
        assertTrue(sessions.take(cookie, "github").isEmpty(), "the session is over");
    }
}
