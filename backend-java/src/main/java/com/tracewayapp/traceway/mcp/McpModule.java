package com.tracewayapp.traceway.mcp;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.Stub;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Cors;

import java.util.List;

/**
 * The Streamable HTTP MCP servers at the origin root ({@code services/mcpmount}): {@code /mcp} (read tools) and
 * {@code /mcp/write}, each also with a trailing slash. Not ported yet.
 */
public final class McpModule implements Module {
    @Override
    public String name() {
        return "mcp";
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        List<String> methods = List.of("GET", "POST", "DELETE", "OPTIONS");
        for (String path : List.of("/mcp", "/mcp/", "/mcp/write", "/mcp/write/")) {
            boolean write = path.startsWith("/mcp/write");
            root.match(methods, path, Cors.MCP_CORS, McpAuth.requireBearer(write ? "/mcp/write" : "/mcp", write),
                    Stub.todo("mcpmount.GinHandler " + path));
        }
    }
}
