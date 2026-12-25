package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(ClosesDatabases.class)
class PasswordResetServiceTest {
    private static final DateTimeFormatter GO = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS xx zzz", Locale.ROOT);

    private TestServer server;
    private PasswordResetService resets;
    private UserRepository users;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        server = new TestServer(directory, Map.of());
        resets = server.parts.get(PasswordResetService.class);
        users = server.parts.get(UserRepository.class);
    }

    @Test
    void aLinkWorksOnce() {
        users.setPasswordResetToken(server.alice, "link", Instant.now().plusSeconds(60));
        resets.reset("link", "another password");
        assertThrows(ApiException.class, () -> resets.reset("link", "one more password"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Asia/Tokyo", "America/Los_Angeles"})
    void aLinkEndsAtItsTimeInWhateverZoneThatWasWritten(String zone) {
        assertTrue(works(zone, Instant.now().plusSeconds(60)));
        assertFalse(works(zone, Instant.now().minusSeconds(60)));
    }

    private boolean works(String zone, Instant expires) {
        users.setPasswordResetToken(server.alice, "link", expires);
        server.parts.get(JdbcClient.class).sql("UPDATE users SET password_reset_expires_at = :expires WHERE id = :id")
                .param("expires", GO.format(expires.atZone(ZoneId.of(zone)))).param("id", server.alice).update();
        return resets.check("link").valid();
    }
}
