package com.tracewayapp.traceway.symbolication.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.http.ClientIp;
import com.tracewayapp.traceway.http.HttpServer;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.http.multipart.MultipartForm;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.Recorder;
import com.tracewayapp.traceway.monitoring.TestSpans;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The scenarios of {@code multipart_upload_test.go} and {@code sourcemap_upload_concurrency_test.go}. */
class UploadsTest {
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

    /** Every place a body can be cut off by the cap answers the cap, whatever is broken about the form because of it. */
    @Test
    void anUploadOverTheCapIsTooLargeWhereverItIsCut() throws Exception {
        String body = body(2, i -> "f" + i + ".map", i -> "x".repeat(20));
        Router router = new Router();
        router.group("").post("/:max", c -> {
            try (MultipartForm form = UploadForm.read(c, Long.parseLong(c.param("max")))) {
                if (form != null) {
                    c.json(200, Map.of("files", form.files("files").size()));
                }
            }
        });
        HttpServer server = new HttpServer(router, new ClientIp(List.of(), ""));
        server.bind(List.of("0"));
        server.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            for (int max = 0; max <= body.length(); max++) {
                assertEquals(max < body.length() ? 413 : 200, post(client, server, max, body, false), "cap " + max);
            }
            assertEquals(413, post(client, server, body.length() - 1, body, true));
            assertEquals(413, post(client, server, body.length() + 10, body + "e".repeat(5000), false));
            assertEquals(400, post(client, server, 5000, body.substring(0, 60), false));
            assertEquals(422, post(client, server, 1 << 20, body(1001, i -> "f", i -> "x"), true));
            for (String query : List.of("?a=1&b=%20", "?")) {
                assertEquals(200, post(client, server, "/5000" + query, body, true), query);
            }
            for (String query : List.of("?a=1;b=2", "?;")) {
                assertEquals(400, post(client, server, "/5000" + query, body, true), query);
            }
        } finally {
            server.stop();
        }
    }

    /** @param declared whether the request says how long it is */
    private static int post(HttpClient client, HttpServer server, int max, String body, boolean declared) throws Exception {
        return post(client, server, "/" + max, body, declared);
    }

    private static int post(HttpClient client, HttpServer server, String path, String body, boolean declared) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.localPort() + path))
                        .header("Content-Type", TYPE)
                        .POST(declared ? HttpRequest.BodyPublishers.ofByteArray(bytes)
                                : HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes)))
                        .build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }
}
