package com.tracewayapp.traceway.services.recordings;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.dto.ingest.RecordingSegment;
import com.tracewayapp.traceway.dto.ingest.RecordingsRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.services.ingest.IngestPermission;
import com.tracewayapp.traceway.services.ingest.IngestPlan;
import com.tracewayapp.traceway.services.ingest.ReportEvent;
import com.tracewayapp.traceway.services.ingest.ReportListener;
import com.tracewayapp.traceway.services.notifications.TestServer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RecordingIngestServiceTest {
    private static final String NONE = "";
    private static final String SOME = UUID.randomUUID().toString();

    private final List<ReportEvent> told = new ArrayList<>();
    private IngestPermission permission = IngestPermission.ALL;
    private Parts parts;
    private Project project;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        TestServer server = new TestServer(directory, Map.of());
        parts = Parts.of(server.db).with(ReportListener.class, told::add).with(IngestPlan.class, _ -> permission);
        project = server.db.transaction(() -> server.parts.get(ProjectRepository.class).findById(server.project)).orElseThrow();
    }

    private static RecordingSegment segment(String exceptionId, String sessionId) {
        return new RecordingSegment(exceptionId, sessionId, 0, new RawJson("[{\"type\":4}]"), null, null, null, null);
    }

    private void accept(List<RecordingSegment> segments) {
        parts.get(RecordingIngestService.class).accept(project, new RecordingsRequest(null, segments));
    }

    /** How many segments the listeners were told of. */
    private int accepted(RecordingSegment... segments) {
        told.clear();
        accept(List.of(segments));
        return told.getFirst().recordingCount();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 101})
    void refusesAnUploadOfNoneOrTooMany(int segments) {
        ApiException refusal =
                assertThrows(ApiException.class, () -> accept(Collections.nCopies(segments, segment(NONE, SOME))));
        assertEquals(400, refusal.status());
        assertEquals("segments must hold between 1 and 100 recording segments", refusal.getMessage());
    }

    @Test
    void leavesOutWhatCouldNeverBeFoundAgain() {
        RecordingSegment empty = new RecordingSegment(NONE, SOME, 1, new RawJson("[]"), null, null, null, null);
        assertEquals(2, accepted(segment(SOME, NONE), segment(NONE, SOME), segment(NONE, NONE), empty));
    }

    @Test
    void withoutExceptionsOnThePlanAClipNeedsItsSession() {
        permission = new IngestPermission(false, true, true);
        assertEquals(1, accepted(segment(SOME, NONE), segment(SOME, SOME)));
    }

    @Test
    void withoutReplaysOnThePlanNothingIsKept() {
        permission = new IngestPermission(true, true, false);
        accept(List.of(segment(NONE, SOME)));
        assertEquals(List.of(), told);
    }
}
