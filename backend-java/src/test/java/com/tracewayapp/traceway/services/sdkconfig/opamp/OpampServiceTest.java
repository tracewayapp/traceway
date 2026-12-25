package com.tracewayapp.traceway.services.sdkconfig.opamp;

import com.google.protobuf.CodedOutputStream;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import com.tracewayapp.traceway.services.sdkconfig.document.RenderedSettings;
import com.tracewayapp.traceway.util.Uuids;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(ClosesDatabases.class)
class OpampServiceTest {
    private static final UUID CLIENT = UUID.fromString("0190a000-0000-7000-8000-000000000001");
    private static final long ACCEPTS_REMOTE_CONFIG = 2;
    private static final String NO_RULES = "{\"schemaVersion\":1}";

    private OpampService opamp;
    private Project project;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        TestServer server = new TestServer(directory, Map.of());
        opamp = server.parts.get(OpampService.class);
        project = server.parts.get(ProjectRepository.class).findById(server.project).orElseThrow();
    }

    private interface Fields {
        void write(CodedOutputStream out) throws IOException;
    }

    private static byte[] message(Fields fields) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        fields.write(out);
        out.flush();
        return bytes.toByteArray();
    }

    /** A client that describes itself, holding the document of this hash. */
    private static byte[] poll(byte[] hash) throws IOException {
        byte[] status = message(out -> out.writeByteArray(1, hash));
        return message(out -> {
            out.writeByteArray(1, Uuids.bytes(CLIENT));
            out.writeByteArray(3, new byte[0]);
            out.writeUInt64(4, ACCEPTS_REMOTE_CONFIG);
            out.writeByteArray(7, status);
        });
    }

    private static String text(ServerAnswer answer) {
        return new String(answer.encode(), StandardCharsets.UTF_8);
    }

    @Test
    void theDocumentIsSentUntilTheClientHasIt() throws IOException {
        ServerAnswer first = opamp.answer(project, poll(new byte[0]), CLIENT.toString());
        assertEquals(200, first.status());
        assertTrue(text(first).contains(NO_RULES));
        byte[] hash = RenderedSettings.sha256(NO_RULES.getBytes(StandardCharsets.UTF_8));
        assertFalse(text(opamp.answer(project, poll(hash), "")).contains(NO_RULES));
    }

    @Test
    void aClientThatLeavesItsDescriptionOutIsAskedForEverything() throws IOException {
        byte[] incomplete = message(out -> out.writeByteArray(1, Uuids.bytes(CLIENT)));
        ServerAnswer expected = ServerAnswer.to(Uuids.bytes(CLIENT));
        expected.askForFullState();
        assertEquals(text(expected), text(opamp.answer(project, incomplete, "")));
    }

    @Test
    void aMessageHasToFitItsHeader() throws IOException {
        assertEquals(400, opamp.answer(project, poll(new byte[0]), UUID.randomUUID().toString()).status());
        assertEquals(400, opamp.answer(project, new byte[] {1, 2, 3}, "").status());
        assertEquals(400, opamp.answer(project, new byte[0], "").status());
    }
}
