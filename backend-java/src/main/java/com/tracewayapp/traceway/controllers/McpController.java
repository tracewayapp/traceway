package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.lifecycle.ShutdownClock;
import com.tracewayapp.traceway.mcp.McpAuth;
import com.tracewayapp.traceway.mcp.api.ApiTransport;
import com.tracewayapp.traceway.mcp.protocol.HttpRefusal;
import com.tracewayapp.traceway.mcp.protocol.StreamableHttp;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.web.ApiRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * The MCP servers: {@code /mcp} with the read tools, and {@code /mcp/write}, which adds those that change something. Their
 * tools call this server's own API as the client, so every check of the API applies.
 *
 * <p>The protocol decides status, headers and body, and streams its answers, so the handlers write the response themselves.
 * {@link McpAuth} checks the credential, because a refusal has to say where to sign in.
 */
@RestController
@Anyone
class McpController {
    private final McpAuth mcpAuth;
    private final StreamableHttp readServer;
    private final StreamableHttp writeServer;

    McpController(McpAuth mcpAuth, ApiTransport api, ShutdownClock shutdownClock) {
        this.mcpAuth = mcpAuth;
        this.readServer = new StreamableHttp(StreamableHttp.Options.of(false, api, shutdownClock::shuttingDown));
        this.writeServer = new StreamableHttp(StreamableHttp.Options.of(true, api, shutdownClock::shuttingDown));
    }

    @RequestMapping(path = {"/mcp", "/mcp/"}, method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.DELETE})
    void read(ApiRequest request, HttpServletResponse response) throws HttpRefusal, IOException, InterruptedException {
        readServer.handle(request, response, mcpAuth.require(request, "/mcp", false));
    }

    @RequestMapping(path = {"/mcp/write", "/mcp/write/"}, method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.DELETE})
    void write(ApiRequest request, HttpServletResponse response) throws HttpRefusal, IOException, InterruptedException {
        writeServer.handle(request, response, mcpAuth.require(request, "/mcp/write", true));
    }

    @ExceptionHandler
    void refuse(HttpRefusal refusal, ApiRequest request, HttpServletResponse response) throws IOException {
        refusal.write(request, response);
    }
}
