package com.tracewayapp.traceway.mcp.api;

import com.tracewayapp.traceway.http.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.Supplier;

/** Hands requests to this process's own HTTP server without a socket, past every middleware a client's request passes. */
public final class InProcessTransport implements ApiTransport {
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final byte[] HEAD_END = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private final Supplier<HttpServer> server;

    /** @param server known only once the server is up, which is after the routes are registered */
    public InProcessTransport(Supplier<HttpServer> server) {
        this.server = server;
    }

    @Override
    public Response send(Request request) throws IOException {
        byte[] answer = server.get().exchange(encode(request), TIMEOUT);
        if (answer == null) {
            throw new IOException("context deadline exceeded (Client.Timeout exceeded while awaiting headers)");
        }
        int head = headEnd(answer);
        String statusLine = new String(answer, 0, Math.min(answer.length, 12), StandardCharsets.US_ASCII);
        if (head < 0 || statusLine.length() < 12) {
            throw new IOException("unexpected EOF");
        }
        byte[] body = new byte[answer.length - head];
        System.arraycopy(answer, head, body, 0, body.length);
        return new Response(Integer.parseInt(statusLine.substring(9)), body);
    }

    /** HTTP/1.0, so the answer is never chunked and ends with the connection. */
    private static byte[] encode(Request request) {
        StringBuilder head = new StringBuilder(request.method()).append(' ').append(request.path()).append(" HTTP/1.0\r\n")
                .append("Host: traceway-mcp.internal\r\n")
                .append("User-Agent: traceway-cli/0.1\r\n")
                .append("Accept: application/json\r\n")
                .append("Authorization: Bearer ").append(request.bearer()).append("\r\n");
        if (request.body() != null) {
            head.append("Content-Type: application/json\r\nContent-Length: ").append(request.body().length).append("\r\n");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(head.append("\r\n").toString().getBytes(StandardCharsets.UTF_8));
        if (request.body() != null) {
            out.writeBytes(request.body());
        }
        return out.toByteArray();
    }

    private static int headEnd(byte[] answer) {
        for (int i = 0; i + HEAD_END.length <= answer.length; i++) {
            if (answer[i] == '\r' && answer[i + 1] == '\n' && answer[i + 2] == '\r' && answer[i + 3] == '\n') {
                return i + HEAD_END.length;
            }
        }
        return -1;
    }
}
