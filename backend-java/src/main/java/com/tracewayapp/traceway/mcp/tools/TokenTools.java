package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.Required;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import java.util.List;
import java.util.Map;

/** The caller's personal access tokens. An agent may only create read tokens. */
final class TokenTools {
    private static final String PATH = "/api/personal-access-tokens";

    static final List<Tool> WRITE = List.of(
            Tool.passThrough("create_read_token", Effect.ADDITIVE, """
                    Create a read-only personal access token (twp_) for the signed-in user, for example for a \
                    host application's backend that issues dashboard links. It reads everything the user can \
                    read, never expires unless expires_in_days is given, and only the dashboard (Account > \
                    Personal Access Tokens) revokes it. Write tokens cannot be created here. The result carries \
                    the token once: hand it to the secret store that needs it (or tell the user how to store it) \
                    and never repeat it in chat, commit it or log it. Recorded in the organization's agent \
                    activity log. Only create when requested by the user; check list_personal_access_tokens \
                    first to avoid duplicates.""",
                    CreateReadToken.class, TokenTools::create),
            Tool.passThrough("list_personal_access_tokens", Effect.READ, """
                    List the signed-in user's personal access tokens: id, name, prefix, scope, last use and \
                    expiry. The tokens themselves are never returned.""",
                    ProjectTools.NoInput.class, (call, in) -> call.rawGet(PATH)));

    private static final int MAX_NAME = 100;
    private static final int MAX_DAYS = 3650;

    private TokenTools() {}

    @ToolInput
    @GoStruct("mcpserver.createReadTokenIn")
    record CreateReadToken(
            @Embedded ProjectIn project,
            @Description("""
                    Name shown in Account > Personal Access Tokens, at most 100 characters, such as the \
                    application and purpose.""")
            @Required String name,
            @Description("Lifetime in whole days, 1 to 3650. Omit for a token that never expires.")
            long expiresInDays) {}

    private static Map<String, Object> create(ToolCall call, CreateReadToken in) throws ToolException, ApiException {
        String path = in.project.path(PATH);
        String name = GoStrings.trimSpace(in.name);
        if (name.isEmpty()) {
            throw ToolException.usage("a token name is required");
        }
        if (GoFormat.runeCount(name) > MAX_NAME) {
            throw ToolException.usage("the token name must be " + MAX_NAME + " characters or fewer");
        }
        if (in.expiresInDays < 0 || in.expiresInDays > MAX_DAYS) {
            throw ToolException.usage("the expiry must be between 1 and " + MAX_DAYS + " days, or 0 for none");
        }
        return call.rawPost(path, new Fields().set("name", name).set("scope", "read")
                .setUnlessEmpty("expiresInDays", in.expiresInDays));
    }
}
