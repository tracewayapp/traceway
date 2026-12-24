package com.tracewayapp.traceway.mcp;

import com.tracewayapp.traceway.agentauth.Issuer;
import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.mcp.api.ApiTransport;
import com.tracewayapp.traceway.mcp.api.InProcessTransport;
import com.tracewayapp.traceway.mcp.protocol.StreamableHttp;
import com.tracewayapp.traceway.middleware.Cors;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.List;

/**
 * The MCP servers at the origin root: {@code /mcp} with the read tools, and {@code /mcp/write}, which adds those that
 * change something. Their tools call this server's own HTTP API as the client, so every check of the API applies.
 */
@Singleton
public final class McpModule implements Module {
    private final McpAuth mcpAuth;
    private final Issuer issuer;

    @Inject
    McpModule(McpAuth mcpAuth, Issuer issuer) {
        this.mcpAuth = mcpAuth;
        this.issuer = issuer;
    }

    @Override
    public String name() {
        return "mcp";
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        ApiTransport transport = new InProcessTransport(app::http);
        mount(app, root, "/mcp", false, transport);
        mount(app, root, "/mcp/write", true, transport);
    }

    private void mount(App app, Router.Group root, String path, boolean write, ApiTransport transport) {
        StreamableHttp handler = new StreamableHttp(issuer, StreamableHttp.Options.of(write, transport, app::shuttingDown));
        for (String alias : List.of(path, path + "/")) {
            root.match(List.of("GET", "POST", "DELETE", "OPTIONS"), alias,
                    Cors.MCP_CORS, mcpAuth.requireBearer(path, write), handler);
        }
    }
}
