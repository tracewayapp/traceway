package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.app.bindings.MonitorDatabase;
import com.tracewayapp.traceway.dto.synthetics.StatusPageRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.synthetics.CheckType;
import com.tracewayapp.traceway.models.synthetics.StatusPage;
import com.tracewayapp.traceway.storage.LocalStore;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StatusPageServiceTest {
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};

    private MonitorDatabase db;
    private StatusPageService service;
    private int organization;
    private int check;

    @BeforeEach
    void open(@TempDir Path dir) throws IOException {
        db = new MonitorDatabase(dir);
        service = db.parts.with(ObjectStore.class, new LocalStore(dir.resolve("storage").toString())).get(StatusPageService.class);
        organization = db.organization();
        check = db.check(CheckType.HTTP, "{}", 60, 1, Instant.now()).id();
    }

    @AfterEach
    void close() {
        db.close();
    }

    private StatusPageRequest request(String slug, String domain, String expected) {
        return new StatusPageRequest("Shop", slug, true, List.of(check), "", domain, expected);
    }

    private StatusPage create(String slug, String domain) {
        return service.create(organization, "traceway.example.com:443", request(slug, domain, ""));
    }

    private String refusal(int status, String slug, String domain) {
        ApiException refused = assertThrows(ApiException.class, () -> create(slug, domain));
        assertEquals(status, refused.status());
        return refused.getMessage();
    }

    @Test
    void refusesTakenAndUnusableAddresses() {
        assertEquals("shop", create(" SHOP ", "status.example.com").slug());
        assertEquals("This slug is already taken.", refusal(422, "shop", ""));
        assertEquals("This custom domain is already used by another status page.", refusal(422, "other", "STATUS.example.com"));
        assertEquals("Custom domain must not be the host Traceway itself is served on.",
                refusal(422, "other", "traceway.example.com"));
        assertTrue(refusal(422, "-", "").startsWith("Slug must be"));
        StatusPageRequest unknownCheck = new StatusPageRequest("Shop", "other", true, Arrays.asList(check, null), "", "", "");
        assertEquals("One of the selected checks does not belong to this organization.",
                assertThrows(ApiException.class, () -> service.create(organization, "", unknownCheck)).getMessage());
    }

    @Test
    void anAgentHasToNameTheRevisionItRead() {
        StatusPage page = create("shop", "");
        String read = page.updatedAt().toString();
        assertEquals(422, assertThrows(ApiException.class,
                () -> service.update(organization, page.id(), true, "", request("shop", "", ""))).status());
        StatusPage edited = service.update(organization, page.id(), true, "", request("store", "", read));
        assertTrue(edited.updatedAt().isAfter(page.updatedAt()));
        assertEquals(409, assertThrows(ApiException.class,
                () -> service.update(organization, page.id(), true, "", request("shop", "", read))).status());
        assertEquals("shop", service.update(organization, page.id(), false, "", request("shop", "", "")).slug());
    }

    @Test
    void readsALogoWithoutHoldingAConnection() throws IOException {
        StatusPage page = create("shop", "");
        InputStream upload = new ByteArrayInputStream(PNG) {
            @Override
            public byte[] readNBytes(int count) throws IOException {
                assertEquals(0, db.mainPool().getHikariPoolMXBean().getActiveConnections());
                return super.readNBytes(count);
            }
        };
        assertEquals("statuspages/" + page.id() + "/logo", service.changeLogo(organization, page.id(), upload).logoKey());
        assertArrayEquals(PNG, service.publicLogo("shop").orElseThrow());
        assertEquals(422, assertThrows(ApiException.class,
                () -> service.changeLogo(organization, page.id(), new ByteArrayInputStream("<svg/>".getBytes()))).status());
        assertEquals(404, assertThrows(ApiException.class,
                () -> service.changeLogo(organization + 1, page.id(), InputStream.nullInputStream())).status());
    }
}
