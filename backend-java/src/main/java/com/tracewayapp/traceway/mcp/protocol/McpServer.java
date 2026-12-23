package com.tracewayapp.traceway.mcp.protocol;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.catalog.Catalog;
import com.tracewayapp.traceway.mcp.catalog.Prompt;
import com.tracewayapp.traceway.mcp.catalog.Resource;
import com.tracewayapp.traceway.mcp.catalog.SkillEntry;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.JsonReadException;
import com.tracewayapp.traceway.mcp.json.RawJson;
import com.tracewayapp.traceway.mcp.json.SegmentJson;
import com.tracewayapp.traceway.mcp.tools.Tool;
import com.tracewayapp.traceway.mcp.tools.ToolCall;
import com.tracewayapp.traceway.util.GoQuote;
import com.tracewayapp.traceway.util.GoText;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Answers the requests of one session's client, apart from what depends on the session's state.
 *
 * @param instanceUrl the address the client connected through
 */
record McpServer(Catalog catalog, String instanceUrl) {
    private static final String NAME = "traceway";
    private static final String TITLE = "Traceway";
    private static final String VERSION = "0.0.1";
    /** Skills are packaged with the server, so they change only with a release. */
    private static final long SKILLS_TTL_MS = 3_600_000;

    // Results, in the order Go writes their members.

    private record Initialized(Map<String, Object> capabilities, String instructions, String protocolVersion, Implementation serverInfo) {}

    private record Implementation(String name, String title, String version) {}

    private record ToolList(long ttlMs, String cacheScope, Collection<Tool> tools) {}

    private record PromptList(long ttlMs, String cacheScope, List<Prompt> prompts) {}

    private record ResourceList(long ttlMs, String cacheScope, Collection<Resource> resources) {}

    private record ResourceTemplateList(long ttlMs, String cacheScope, List<Object> resourceTemplates) {}

    private record Contents(long ttlMs, String cacheScope, List<Content> contents) {}

    private record Content(String uri, String mimeType, String text) {}

    private record SkillList(@OmitEmpty String resultType, @OmitEmpty long ttlMs, @OmitEmpty String cacheScope, List<SkillEntry> skills) {}

    private record SkillAnswer(@OmitEmpty String resultType, @OmitEmpty long ttlMs, @OmitEmpty String cacheScope, SkillEntry skill) {}

    private record PromptAnswer(List<PromptMessage> messages) {}

    private record PromptMessage(Text content, String role) {}

    private record Text(String type, String text) {
        Text(String text) {
            this("text", text);
        }
    }

    private record ToolAnswer(List<Text> content, RawJson structuredContent) {}

    private record ToolFailure(List<Text> content, boolean isError) {}

    /**
     * @param params the request's parameters, which may be missing
     * @param call   what a tool runs with
     */
    Object answer(Method method, RawJson params, ToolCall call) throws RpcException {
        Object read = read(method, params);
        return switch (read) {
            case null -> throw method == Method.INITIALIZE
                    ? new RpcException(0, "handling 'initialize': missing required \"params\"")
                    : new RpcException(RpcException.INVALID_REQUEST,
                            "handling '" + method.wire + "': invalid request: missing required \"params\"");
            case Method.Initialize in -> initialize(in);
            case Method.Ping in -> Map.of();
            case Method.SetLevel in -> Map.of();
            case Method.ListTools in -> new ToolList(0, "public", onePage(in.cursor(), catalog.tools()));
            case Method.ListPrompts in -> new PromptList(0, "public", onePage(in.cursor(), catalog.prompts()));
            case Method.ListResources in -> new ResourceList(0, "public", onePage(in.cursor(), catalog.resources()));
            case Method.ListResourceTemplates in -> new ResourceTemplateList(0, "public", onePage(in.cursor(), List.of()));
            case Method.ReadResource in -> read(in);
            case Method.ListSkills in -> skills(in);
            case Method.GetSkill in -> skill(in);
            case Method.GetPrompt in -> prompt(in);
            case Method.CallTool in -> tool(in, call);
            default -> throw notFound(method);
        };
    }

    static RpcException notFound(Method method) {
        return new RpcException(RpcException.METHOD_NOT_FOUND, "method not found: \"" + method.wire + "\"");
    }

    private static RpcException invalid(String message) {
        return new RpcException(RpcException.INVALID_PARAMS, message);
    }

    /** The parameters as the method's record; null when it needs some and they are missing. */
    static Object read(Method method, RawJson params) throws RpcException {
        if (params == null || params.isNull()) {
            return method.params.required() ? null : decode(method, new RawJson(new byte[] {'{', '}'}));
        }
        return decode(method, params);
    }

    private static Object decode(Method method, RawJson params) throws RpcException {
        try {
            return SegmentJson.decode(params.bytes(), method.type);
        } catch (JsonReadException e) {
            String type = method == Method.INITIALIZE ? "mcp.InitializeParams"
                    : method.type.getAnnotation(GoStruct.class).value();
            throw invalid("handling '" + method.wire + "': invalid params: unmarshaling " + GoQuote.quote(params.bytes())
                    + " into a *" + type + ": " + e.getMessage());
        }
    }

    private Initialized initialize(Method.Initialize in) {
        Map<String, Object> changing = Map.of("listChanged", true);
        Map<String, Object> capabilities = GoJson.h("extensions", Map.of("io.modelcontextprotocol/skills", Map.of()),
                "prompts", changing, "resources", changing, "tools", changing);
        return new Initialized(capabilities, catalog.instructions(instanceUrl), Versions.negotiate(in.protocolVersion()),
                new Implementation(NAME, TITLE, VERSION));
    }

    /** Lists are never split, so any cursor is one this server did not hand out. */
    private static <T> T onePage(String cursor, T list) throws RpcException {
        if (!cursor.isEmpty()) {
            throw invalid("invalid params");
        }
        return list;
    }

    private RawJson read(Method.ReadResource in) throws RpcException {
        Resource resource = catalog.resource(in.uri());
        if (resource == null) {
            throw new RpcException(RpcException.INVALID_PARAMS, "Resource not found",
                    new RawJson(GoJson.encode(Map.of("uri", in.uri()))));
        }
        return escaped(new Contents(0, "public", List.of(new Content(resource.uri(), resource.mimeType(), resource.text()))));
    }

    /** Results carry a type and cache hints only since the revision that introduced them. */
    private static boolean cacheable(Map<String, Object> meta) {
        return meta != null && meta.get(Versions.META_KEY) instanceof String version && Versions.from(version, Versions.STATELESS);
    }

    private SkillList skills(Method.ListSkills in) throws RpcException {
        if (!in.cursor().isEmpty()) {
            throw invalid("invalid cursor: skills/list returns every skill in one page");
        }
        return cacheable(in._meta()) ? new SkillList("complete", SKILLS_TTL_MS, "public", catalog.skills())
                : new SkillList("", 0, "", catalog.skills());
    }

    private SkillAnswer skill(Method.GetSkill in) throws RpcException {
        if (in.uri().isEmpty()) {
            throw invalid("missing required uri");
        }
        SkillEntry skill = catalog.skill(in.uri());
        if (skill == null) {
            throw invalid("No skill is served at " + in.uri());
        }
        return cacheable(in._meta()) ? new SkillAnswer("complete", SKILLS_TTL_MS, "public", skill) : new SkillAnswer("", 0, "", skill);
    }

    private RawJson prompt(Method.GetPrompt in) throws RpcException {
        Prompt prompt = catalog.prompt(in.name());
        if (prompt == null) {
            throw invalid("unknown prompt " + GoText.quote(in.name()));
        }
        String argument = in.arguments() == null ? null : in.arguments().get(prompt.argument().name());
        if (argument == null && prompt.argument().required()) {
            throw invalid("invalid params: missing required argument " + GoText.quote(prompt.argument().name())
                    + " for prompt " + GoText.quote(in.name()));
        }
        String text = prompt.text().apply(argument == null ? "" : argument);
        return escaped(new PromptAnswer(List.of(new PromptMessage(new Text(text), "user"))));
    }

    private RawJson tool(Method.CallTool in, ToolCall call) throws RpcException {
        Tool tool = catalog.tool(in.name());
        if (tool == null) {
            throw invalid("unknown tool " + GoText.quote(in.name()));
        }
        try {
            byte[] answer = tool.answer(call, arguments(in.arguments()));
            RawJson structured = new RawJson(answer);
            return escaped(new ToolAnswer(List.of(new Text(structured.text())), structured));
        } catch (JsonReadException e) {
            return failure("validating \"arguments\": unmarshaling arguments: " + e.getMessage());
        } catch (Tool.CallException e) {
            return failure(e.getMessage());
        }
    }

    private static Map<String, Object> arguments(RawJson raw) throws JsonReadException {
        Map<String, Object> arguments = raw == null ? null : SegmentJson.read(raw.bytes()).decodeObject();
        return arguments == null ? Map.of() : arguments;
    }

    /** Tells the model, rather than the client's program, what went wrong. */
    private static RawJson failure(String message) {
        return escaped(new ToolFailure(List.of(new Text(message)), true));
    }

    /** Texts are written with HTML characters escaped, unlike the rest of an answer. */
    private static RawJson escaped(Object value) {
        return new RawJson(GoJson.encode(value));
    }
}
