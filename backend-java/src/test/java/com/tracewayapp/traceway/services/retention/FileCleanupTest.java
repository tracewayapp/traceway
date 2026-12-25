package com.tracewayapp.traceway.services.retention;

import com.tracewayapp.traceway.monitoring.Recorder;
import io.opentelemetry.api.trace.StatusCode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileCleanupTest {
    @TempDir
    Path directory;

    private Path file(String name, int ageDays) throws IOException {
        Path file = directory.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, name);
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(Duration.ofDays(ageDays))));
        return file;
    }

    private int clean() {
        return new FileCleanup("recordings", directory, 30).removeOld();
    }

    @Test
    void onlyADirectoryOfItsOwnIsCleaned() {
        assertFalse(FileCleanup.isDedicated(Path.of("/")));
        assertFalse(FileCleanup.isDedicated(Path.of("/recordings")));
        assertTrue(FileCleanup.isDedicated(Path.of("/storage/recordings")));
        assertTrue(FileCleanup.isDedicated(Path.of("/var/lib/traceway/recordings")));
    }

    @Test
    void removesOldFilesAndTheDirectoriesThatLeavesEmpty() throws IOException {
        Path alone = file("project-1/sessions/abc/0.json", 40);
        Path old = file("project-2/old.json", 40);
        Path fresh = file("project-2/fresh.json", 1);
        assertEquals(2, clean());
        assertFalse(Files.exists(alone));
        assertFalse(Files.exists(directory.resolve("project-1")));
        assertFalse(Files.exists(old));
        assertTrue(Files.exists(fresh));
        assertEquals(0, clean());
    }

    @Test
    void keepsTheDirectoryItself() throws IOException {
        file("old.json", 40);
        assertEquals(1, clean());
        assertTrue(Files.isDirectory(directory));
    }

    @Test
    void aMissingDirectoryIsLeftMissing() {
        Path missing = directory.resolve("missing");
        assertEquals(0, new FileCleanup("recordings", missing, 30).removeOld());
        assertFalse(Files.exists(missing));
    }

    @Test
    void aRunThatRemovesNothingIsNotReported() throws Exception {
        file("project/fresh.json", 1);
        try (Recorder recorder = new Recorder()) {
            new FileCleanup("recordings", directory, 30).run();
            assertEquals(List.of(), recorder.spanNames());
            file("project/old.json", 40);
            new FileCleanup("recordings", directory, 30).run();
            assertEquals(List.of("retention.recordings"), recorder.spanNames());
        }
    }

    @Test
    void aFileInPlaceOfTheDirectoryFailsTheTask() throws Exception {
        Path file = file("not-a-directory", 40);
        try (Recorder recorder = new Recorder()) {
            new FileCleanup("recordings", file, 30).run();
            assertTrue(Files.exists(file));
            assertEquals(StatusCode.ERROR, recorder.span("retention.recordings").getStatus().getStatusCode());
        }
    }
}
