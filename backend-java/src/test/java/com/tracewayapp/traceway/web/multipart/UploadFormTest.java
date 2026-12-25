package com.tracewayapp.traceway.web.multipart;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.web.ApiRequest;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class UploadFormTest {
    private static final String END = "--test--\r\n";

    private final Server server = new Server(0);
    private final HttpClient client = HttpClient.newHttpClient();

    /** Reads the form of a request to {@code /<cap>}. */
    private static final class Uploads extends HttpServlet {
        @Override
        protected void doPost(HttpServletRequest request, HttpServletResponse response) {
            long cap = Long.parseLong(request.getPathInfo().substring(1));
            try (MultipartForm form = new UploadForm(new ApiRequest(request), cap).read()) {
                response.setStatus(form.files("files").isEmpty() ? 204 : 200);
            } catch (ApiException e) {
                response.setStatus(e.status());
            }
        }
    }

    @BeforeEach
    void start() throws Exception {
        ServletContextHandler context = new ServletContextHandler();
        context.addServlet(new ServletHolder(new Uploads()), "/*");
        server.setHandler(context);
        server.start();
    }

    @AfterEach
    void stop() throws Exception {
        client.close();
        server.stop();
    }

    private static String files(int count) {
        return ("--test\r\nContent-Disposition: form-data; name=\"files\"; filename=\"app.js.map\"\r\n\r\n" + "x".repeat(20)
                + "\r\n").repeat(count);
    }

    /** @param declared whether the request says how long it is */
    private int post(String target, String body, boolean declared) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getURI().getPort() + "/" + target))
                        .header("Content-Type", "multipart/form-data; boundary=test")
                        .POST(declared ? HttpRequest.BodyPublishers.ofByteArray(bytes)
                                : HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes)))
                        .build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    /** Whatever is broken about the form because it was cut off, the answer is the cap. */
    @Test
    void anUploadOverTheCapIsTooLargeWhereverItIsCut() throws Exception {
        String body = files(2) + END;
        for (int cap = 0; cap <= body.length(); cap++) {
            assertEquals(cap < body.length() ? 413 : 200, post(Integer.toString(cap), body, false), "cap " + cap);
        }
        assertEquals(413, post(Integer.toString(body.length() - 1), body, true));
        assertEquals(413, post(Integer.toString(body.length() + 10), body + "e".repeat(5000), false));
    }

    @Test
    void refusesABrokenFormAndOneOfTooManyFiles() throws Exception {
        assertEquals(400, post("5000", (files(1) + END).substring(0, 60), false));
        assertEquals(422, post("1000000", files(1001) + END, true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"?a=1&b=%20", "?"})
    void takesAQueryStringAlong(String query) throws Exception {
        assertEquals(200, post("5000" + query, files(1) + END, true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"?a=1;b=2", "?;"})
    void refusesABrokenQueryString(String query) throws Exception {
        assertEquals(400, post("5000" + query, files(1) + END, true));
    }
}
