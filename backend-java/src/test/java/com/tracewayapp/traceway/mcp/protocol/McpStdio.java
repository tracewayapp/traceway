package com.tracewayapp.traceway.mcp.protocol;

import com.tracewayapp.traceway.mcp.api.ApiClient;
import com.tracewayapp.traceway.mcp.api.ApiTransport;
import com.tracewayapp.traceway.mcp.catalog.Catalog;
import com.tracewayapp.traceway.mcp.json.RawJson;
import com.tracewayapp.traceway.mcp.json.SegmentJson;
import com.tracewayapp.traceway.mcp.tools.Tool;
import com.tracewayapp.traceway.mcp.tools.ToolCall;
import com.tracewayapp.traceway.json.GoJson;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * The MCP server over stdin and stdout, against any Traceway instance: takes the place of {@code traceway mcp} in
 * {@code backend-rust/tests}, whose suites then compare the Java tools with the Go ones on the same server. Set up like
 * the CLI, by {@code TRACEWAY_URL}, {@code TRACEWAY_TOKEN} and {@code TRACEWAY_PROJECT}; the argument {@code write} adds
 * the write tools.
 */
public final class McpStdio {
    private McpStdio() {}

    public static void main(String[] args) throws Exception {
        String url = System.getenv("TRACEWAY_URL");
        String project = System.getenv().getOrDefault("TRACEWAY_PROJECT", "");
        boolean write = args.length > 0 && args[0].equals("write");
        McpServer server = new McpServer(Catalog.of(write, CloudInstance.matches(url)), url);
        ToolCall call = new ToolCall(new ApiClient(overHttp(url), System.getenv("TRACEWAY_TOKEN")), url);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line = in.readLine(); line != null; line = in.readLine()) {
            Messages.Request request = (Messages.Request) Messages.read(line.getBytes(StandardCharsets.UTF_8)).messages().getFirst();
            if (!request.call()) {
                continue;
            }
            byte[] answer;
            try {
                Method method = Method.named(request.method());
                RawJson params = method == Method.TOOLS_CALL ? withProject(server, request.params(), project) : request.params();
                answer = Messages.result(request.id(), server.answer(method, params, call));
            } catch (RpcException e) {
                answer = Messages.error(request.id(), e);
            }
            System.out.write(answer);
            System.out.write('\n');
            System.out.flush();
        }
    }

    /** The CLI's selected project, which the HTTP servers have none of. */
    @SuppressWarnings("unchecked")
    private static RawJson withProject(McpServer server, RawJson raw, String project) throws Exception {
        Map<String, Object> params = SegmentJson.read(raw.bytes()).decodeObject();
        Tool tool = server.catalog().tool((String) params.get("name"));
        if (!project.isEmpty() && tool != null && tool.inputSchema().properties().containsKey("project_id")) {
            ((Map<String, Object>) params.get("arguments")).putIfAbsent("project_id", project);
        }
        return new RawJson(GoJson.encode(params));
    }

    private static ApiTransport overHttp(String url) {
        HttpClient http = HttpClient.newHttpClient();
        return request -> {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url + request.path())).timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer " + request.bearer()).header("Accept", "application/json");
            if (request.body() != null) {
                builder.header("Content-Type", "application/json");
            }
            builder.method(request.method(), request.body() == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(request.body()));
            try {
                HttpResponse<byte[]> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
                return new ApiTransport.Response(response.statusCode(), response.body());
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
        };
    }
}
