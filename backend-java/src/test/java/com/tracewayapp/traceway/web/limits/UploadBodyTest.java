package com.tracewayapp.traceway.web.limits;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.Recorder;
import com.tracewayapp.traceway.monitoring.TestSpans;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.web.ApiRequest;
import io.opentelemetry.sdk.trace.data.SpanData;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.zip.GZIPOutputStream;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class UploadBodyTest {
    private static final byte[] CONTENT = new byte[1000];

    /** Times the reading with a span of its own, as the controller of a report does. */
    private static final class Uploads extends HttpServlet {
        @Override
        protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
            Monitoring.runTask("request", () -> {
                UploadBody body = new UploadBody(new ApiRequest(request), 1 << 20);
                try (TracedSpan _ = Monitoring.startSpan("reading")) {
                    body.read();
                }
                response.setStatus(body.size() == CONTENT.length ? 200 : 500);
            });
        }
    }

    private static byte[] gzip(byte[] content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(content);
        }
        return out.toByteArray();
    }

    @Test
    void notesTheSizesOnTheSpanOfTheRequest() throws Exception {
        byte[] sent = gzip(CONTENT);
        Server server = new Server(0);
        ServletContextHandler context = new ServletContextHandler();
        context.addServlet(new ServletHolder(new Uploads()), "/*");
        server.setHandler(context);
        server.start();
        try (Recorder recorder = new Recorder(); HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest upload = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getURI().getPort()))
                    .header("Content-Encoding", "gzip").POST(HttpRequest.BodyPublishers.ofByteArray(sent)).build();
            assertEquals(200, client.send(upload, HttpResponse.BodyHandlers.discarding()).statusCode());
            SpanData request = recorder.span("request");
            assertEquals(Integer.toString(sent.length), TestSpans.text(request, "ingest.body.wire_bytes"));
            assertEquals(Integer.toString(CONTENT.length), TestSpans.text(request, "ingest.body.decoded_bytes"));
            assertNull(TestSpans.text(recorder.span("reading"), "ingest.body.wire_bytes"));
        } finally {
            server.stop();
        }
    }
}
