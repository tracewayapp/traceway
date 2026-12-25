package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.dto.accounts.AcceptInvitationRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.Invitation;
import com.tracewayapp.traceway.repositories.transactional.InvitationRepository;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.security.BearerIdentity;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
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
class JoinServiceTest {
    private static final String CAROL = "carol@example.com";

    private TestServer server;
    private JoinService join;
    private InvitationRepository invitations;
    private UserRepository users;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        server = new TestServer(directory, Map.of());
        join = server.parts.get(JoinService.class);
        invitations = server.parts.get(InvitationRepository.class);
        users = server.parts.get(UserRepository.class);
    }

    private Invitation invited(String email, Instant expires) {
        return invitations.create(server.organization, email, "readonly", server.alice, expires);
    }

    private Invitation invited(String email) {
        return invited(email, Instant.now().plusSeconds(60));
    }

    private int refusal(Executable call) {
        return assertThrows(ApiException.class, call).status();
    }

    @Test
    void theLinkMakesAnAccountWhoseAddressIsProven() {
        Invitation invitation = invited(CAROL);
        assertFalse(join.info(invitation.token()).existsAsUser());
        AcceptInvitationRequest request = new AcceptInvitationRequest("Carol", "long enough");
        join.register(invitation.token(), request, "https://traceway.example");

        int carol = users.findByEmail(CAROL).filter(user -> user.emailVerifiedAt() != null).orElseThrow().id();
        assertEquals("readonly", server.parts.get(OrganizationRepository.class).getUserRole(server.organization, carol));
        assertEquals(410, refusal(() -> join.register(invitation.token(), request, "")));
        assertEquals(404, refusal(() -> join.info("unknown")));
    }

    @Test
    void anInvitationIsForItsAddressAndItsTime() {
        int carol = users.create(CAROL, "Carol", "x").id();
        BearerIdentity caller = new BearerIdentity(carol, CAROL, null, "", BearerIdentity.SESSION, "");
        assertEquals(403, refusal(() -> join.accept(invited("dave@example.com").token(), caller)));
        Invitation expired = invited(CAROL, Instant.now().minusSeconds(1));
        assertEquals(410, refusal(() -> join.accept(expired.token(), caller)));
        invitations.deletePending(expired.id());
        assertEquals(1, join.accept(invited(CAROL).token(), caller).size());
        assertEquals(409, refusal(() -> join.accept(invited(CAROL).token(), caller)));
    }

    @Test
    void theDashboardShowsInvitationsOnceTheAddressIsProven() {
        int carol = users.create(CAROL, "Carol", "x").id();
        Invitation invitation = invited("Carol@Example.com");
        assertTrue(join.mine(carol).invitations().isEmpty());
        assertEquals(404, refusal(() -> join.acceptMine(carol, invitation.id(), "")));

        users.markEmailVerified(carol, CAROL);
        assertEquals(invitation.id(), join.mine(carol).invitations().getFirst().id());
        assertEquals(server.organization, join.acceptMine(carol, invitation.id(), "").organizationId());
        assertTrue(join.mine(carol).invitations().isEmpty());
        assertEquals(401, refusal(() -> join.mine(0)));
    }
}
