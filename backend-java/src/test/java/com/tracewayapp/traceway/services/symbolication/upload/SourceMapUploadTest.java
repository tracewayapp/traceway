package com.tracewayapp.traceway.services.symbolication.upload;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.Recorder;
import com.tracewayapp.traceway.monitoring.TestSpans;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.web.multipart.MultipartForm;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceMapUploadTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final String PREFIX = "sourcemaps/" + PROJECT + "/";
    private static final String TYPE = "multipart/form-data; boundary=test";

    @TempDir
    Path directory;

    private static String body(int count, IntFunction<String> name, IntFunction<String> content) {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < count; i++) {
            body.append("--test\r\nContent-Disposition: form-data; name=\"files\"; filename=\"").append(name.apply(i))
                    .append("\"\r\n\r\n").append(content.apply(i)).append("\r\n");
        }
        return body.append("--test--\r\n").toString();
    }

    private static void store(ObjectStore store, int count, IntFunction<String> name, IntFunction<String> content) throws IOException {
        byte[] body = body(count, name, content).getBytes(StandardCharsets.UTF_8);
        try (MultipartForm form = MultipartForm.parse(TYPE, new ByteArrayInputStream(body), 8 << 20)) {
            new SourceMapUpload(new UploadListener() {}, PROJECT, store).store(form.files("files"));
        }
    }

    @Test
    void storesSeveralFilesAtATimeWithinABound() throws Exception {
        ObservedStore store = new ObservedStore(directory, 5);
        store(store, 80, i -> "chunk-" + i + ".js.map", i -> "{\"debugId\":\"00000000-0000-4000-8000-%012d\"}".formatted(i));
        assertEquals(160, store.writes.get());
        assertTrue(store.peak.get() > 1 && store.peak.get() <= 8, "peak " + store.peak);
        assertEquals(store.text(PREFIX + "chunk-7.js.map"), store.text(PREFIX + "by-debug-id/00000000-0000-4000-8000-000000000007.js.map"));
    }

    @Test
    void theLastFileOfANameStays() throws Exception {
        ObservedStore store = new ObservedStore(directory, 1);
        String debugId = "11111111-2222-4333-8444-555555555555";
        store(store, 40, i -> "app.js.map", i -> "{\"debugId\":\"" + debugId + "\",\"x\":" + i + "}");
        assertTrue(store.text(PREFIX + "app.js.map").endsWith("\"x\":39}"));
        assertTrue(store.text(PREFIX + "by-debug-id/" + debugId + ".js.map").endsWith("\"x\":39}"));
    }

    @Test
    void tracesEveryStepOfAFile() throws Exception {
        try (Recorder recorder = new Recorder()) {
            Monitoring.runTask("upload", () -> store(new ObservedStore(directory, 0), 1, i -> "app.js.map",
                    i -> "{\"debugId\":\"11111111-2222-4333-8444-555555555555\"}"));
            assertEquals(List.of("sourcemap.read_file", "sourcemap.write_file", "sourcemap.invalidate_cache",
                    "sourcemap.extract_debug_id", "sourcemap.write_debug_id_alias", "sourcemap.invalidate_cache", "upload"),
                    recorder.spanNames());
            String task = recorder.span("upload").getSpanId();
            assertTrue(recorder.spans().stream().allMatch(s -> s.getSpanId().equals(task) || s.getParentSpanId().equals(task)));
            for (String name : List.of("sourcemap.read_file", "sourcemap.write_file", "sourcemap.write_debug_id_alias")) {
                assertEquals("50", TestSpans.text(recorder.span(name), "upload.bytes"), name);
            }
        }
    }

    @Test
    void stopsWhenTheStoreFails() throws Exception {
        ObservedStore store = new ObservedStore(directory, 5);
        store.failing = "/chunk-3.js";
        IOException failure = assertThrows(IOException.class, () -> store(store, 200, i -> "chunk-" + i + ".js", i -> "x"));
        assertTrue(failure.getMessage().contains("synthetic storage failure"), failure.getMessage());
        assertTrue(store.writes.get() <= 100, "writes " + store.writes);
    }
}
