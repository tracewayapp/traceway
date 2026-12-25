package com.tracewayapp.traceway.mcp.protocol;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.catalog.Catalog;
import com.tracewayapp.traceway.mcp.catalog.Prompt;
import com.tracewayapp.traceway.mcp.catalog.Resource;
import com.tracewayapp.traceway.mcp.catalog.SkillEntry;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.JsonReadException;
import com.tracewayapp.traceway.mcp.json.RawJson;
import com.tracewayapp.traceway.mcp.json.SegmentJson;
import com.tracewayapp.traceway.mcp.tools.Effect;
import com.tracewayapp.traceway.mcp.tools.Tool;
import com.tracewayapp.traceway.mcp.tools.ToolCall;
import com.tracewayapp.traceway.util.Quoting;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Answers the requests of one session's client, apart from what depends on the session's state.
 *
 * @param instanceUrl the address the client connected through
 */
record McpServer(Catalog catalog, String instanceUrl) {
    private static final Implementation SELF = new Implementation("traceway", "Traceway", "0.0.1");
    private static final Capabilities CAPABILITIES = capabilities();
    private static final String CLIENT_INFO = "io.modelcontextprotocol/clientInfo";
    private static final String CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";
    /** Skills are packaged with the server, so they change only with a release. */
    private static final long SKILLS_TTL_MS = 3_600_000;

    // Results, in the order Go writes their members.

    private record Initialized(Capabilities capabilities, String instructions, String protocolVersion,
            Implementation serverInfo) {}

    private record Implementation(String name, String title, String version) {}

    private record Discovered(String resultType, Map<String, Object> _meta, long ttlMs, String cacheScope,
            List<String> supportedVersions, Capabilities capabilities, String instructions) {}

    private record ToolList(long ttlMs, String cacheScope, List<ListedTool> tools) {}

    /** Schemas are written with HTML characters escaped, unlike the texts around them. */
    private record ListedTool(Effect.Annotations annotations, String description, RawJson inputSchema, String name,
            RawJson outputSchema) {
        ListedTool(Tool tool) {
            this(tool.annotations(), tool.description(), escaped(tool.inputSchema()), tool.name(), escaped(tool.outputSchema()));
        }
    }

    private record PromptList(long ttlMs, String cacheScope, List<Prompt> prompts) {}

    private record ResourceList(long ttlMs, String cacheScope, Collection<Resource> resources) {}

    private record ResourceTemplateList(long ttlMs, String cacheScope, List<Object> resourceTemplates) {}

    private record Contents(long ttlMs, String cacheScope, List<Content> contents) {}

    private record Content(String uri, String mimeType, String text) {}

    private record SkillList(@OmitEmpty String resultType, @OmitEmpty long ttlMs, @OmitEmpty String cacheScope,
            List<SkillEntry> skills) {}

    private record SkillAnswer(@OmitEmpty String resultType, @OmitEmpty long ttlMs, @OmitEmpty String cacheScope,
            SkillEntry skill) {}

    private record PromptAnswer(List<PromptMessage> messages) {}

    private record PromptMessage(Text content, String role) {}

    private record Text(String type, String text) {
        Text(String text) {
            this("text", text);
        }
    }

    private record ToolAnswer(List<Text> content, RawJson structuredContent) {}

    private record ToolFailure(List<Text> content, boolean isError) {}

    private record ListChanges(boolean listChanged) {}

    private record Capabilities(Map<String, Object> extensions, ListChanges prompts, ListChanges resources, ListChanges tools) {}

    private static Capabilities capabilities() {
        ListChanges changing = new ListChanges(true);
        return new Capabilities(Map.of("io.modelcontextprotocol/skills", Map.of()), changing, changing, changing);
    }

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
            case Method.ListTools in -> new ToolList(0, "public",
                    onePage(in.cursor(), catalog.tools()).stream().map(ListedTool::new).toList());
            case Method.ListPrompts in -> new PromptList(0, "public", onePage(in.cursor(), catalog.prompts()));
            case Method.ListResources in -> new ResourceList(0, "public", onePage(in.cursor(), catalog.resources()));
            case Method.ListResourceTemplates in -> new ResourceTemplateList(0, "public", onePage(in.cursor(), List.of()));
            case Method.ReadResource in -> read(in);
            case Method.ListSkills in -> skills(in);
            case Method.GetSkill in -> skill(in);
            case Method.GetPrompt in -> prompt(in);
            case Method.CallTool in -> tool(in, call);
            case Method.Complete in -> throw refusal(in);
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
        Object read;
        String problem;
        try {
            read = SegmentJson.decode(params.bytes(), method.type);
            problem = read instanceof Method.Complete in && in.ref() != null ? in.ref().problem() : null;
        } catch (JsonReadException e) {
            read = null;
            problem = e.getMessage();
        }
        if (problem == null) {
            return read;
        }
        String unread = "unmarshaling " + Quoting.quote(params.bytes()) + " into a *"
                + method.type.getAnnotation(GoStruct.class).value() + ": " + problem;
        throw method == Method.INITIALIZE ? new RpcException(0, "handling 'initialize': " + unread)
                : invalid("handling '" + method.wire + "': invalid params: " + unread);
    }

    /** This server completes nothing, which it says only to a request that is otherwise in order. */
    private static RpcException refusal(Method.Complete in) {
        if (in.ref() == null) {
            return invalid("invalid params: missing required 'ref' field");
        }
        return in.argument().name().isEmpty() ? invalid("invalid params: missing required 'argument.name' field")
                : notFound(Method.COMPLETE);
    }

    private Initialized initialize(Method.Initialize in) {
        return new Initialized(CAPABILITIES, catalog.instructions(instanceUrl), Versions.negotiate(in.protocolVersion()), SELF);
    }

    /**
     * Tells a client of the revision without sessions which others are served.
     *
     * @param meta the request's {@code _meta}, which names a revision
     */
    Object discover(Map<?, ?> meta) throws RpcException {
        String version = (String) meta.get(Versions.META_KEY);
        if (!Versions.KNOWN.contains(version)) {
            throw new RpcException(RpcException.UNSUPPORTED_VERSION, "unsupported protocol version",
                    new RpcException.VersionData(Versions.KNOWN, version));
        }
        if (meta.containsKey(CLIENT_INFO) && !readable(meta.get(CLIENT_INFO), Method.Implementation.class)) {
            throw invalid("invalid _meta field " + Quoting.quote(CLIENT_INFO));
        }
        if (!readable(meta.get(CLIENT_CAPABILITIES), Method.Capabilities.class)) {
            throw invalid("missing or invalid _meta field " + Quoting.quote(CLIENT_CAPABILITIES));
        }
        return new Discovered("complete", Map.of("io.modelcontextprotocol/serverInfo", SELF), 0, "public", Versions.SERVED,
                CAPABILITIES, catalog.instructions(instanceUrl));
    }

    private static boolean readable(Object value, Class<?> type) {
        try {
            return value != null && SegmentJson.decode(Json.encode(value), type) != null;
        } catch (JsonReadException e) {
            return false;
        }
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
                    new RawJson(Json.encode(Map.of("uri", in.uri()))));
        }
        return escaped(new Contents(0, "public", List.of(new Content(resource.uri(), resource.mimeType(), resource.text()))));
    }

    /** Results carry a type and cache hints only since the revision that introduced them. */
    private static boolean cacheable(Map<String, Object> meta) {
        return meta != null && meta.get(Versions.META_KEY) instanceof String version
                && Versions.from(version, Versions.STATELESS);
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
        return cacheable(in._meta()) ? new SkillAnswer("complete", SKILLS_TTL_MS, "public", skill)
                : new SkillAnswer("", 0, "", skill);
    }

    private RawJson prompt(Method.GetPrompt in) throws RpcException {
        Prompt prompt = catalog.prompt(in.name());
        if (prompt == null) {
            throw invalid("unknown prompt " + Quoting.quote(in.name()));
        }
        String argument = in.arguments() == null ? null : in.arguments().get(prompt.argument().name());
        if (argument == null && prompt.argument().required()) {
            throw invalid("invalid params: missing required argument " + Quoting.quote(prompt.argument().name())
                    + " for prompt " + Quoting.quote(in.name()));
        }
        String text = prompt.text().apply(argument == null ? "" : argument);
        return escaped(new PromptAnswer(List.of(new PromptMessage(new Text(text), "user"))));
    }

    private RawJson tool(Method.CallTool in, ToolCall call) throws RpcException {
        Tool tool = catalog.tool(in.name());
        if (tool == null) {
            throw invalid("unknown tool " + Quoting.quote(in.name()));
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
        return new RawJson(Json.encode(value));
    }
}
