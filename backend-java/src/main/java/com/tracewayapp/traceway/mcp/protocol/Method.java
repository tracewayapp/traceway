package com.tracewayapp.traceway.mcp.protocol;

import com.tracewayapp.traceway.json.KeepNull;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.RawJson;
import com.tracewayapp.traceway.util.Quoting;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** The methods a client may call, with the parameters each reads. */
enum Method {
    INITIALIZE("initialize", Params.REQUIRED, Initialize.class),
    PING("ping", Params.OPTIONAL, Ping.class),
    DISCOVER("server/discover", Params.OPTIONAL, null),
    TOOLS_LIST("tools/list", Params.OPTIONAL, ListTools.class),
    TOOLS_CALL("tools/call", Params.REQUIRED, CallTool.class),
    PROMPTS_LIST("prompts/list", Params.OPTIONAL, ListPrompts.class),
    PROMPTS_GET("prompts/get", Params.REQUIRED, GetPrompt.class),
    RESOURCES_LIST("resources/list", Params.OPTIONAL, ListResources.class),
    RESOURCE_TEMPLATES_LIST("resources/templates/list", Params.OPTIONAL, ListResourceTemplates.class),
    RESOURCES_READ("resources/read", Params.REQUIRED, ReadResource.class),
    RESOURCES_SUBSCRIBE("resources/subscribe", Params.REQUIRED, Subscribe.class),
    RESOURCES_UNSUBSCRIBE("resources/unsubscribe", Params.REQUIRED, Unsubscribe.class),
    SKILLS_LIST("skills/list", Params.OPTIONAL, ListSkills.class),
    SKILLS_GET("skills/get", Params.OPTIONAL, GetSkill.class),
    COMPLETE("completion/complete", Params.REQUIRED, Complete.class),
    SET_LEVEL("logging/setLevel", Params.REQUIRED, SetLevel.class),
    LISTEN("subscriptions/listen", Params.REQUIRED, Listen.class),

    CANCELLED("notifications/cancelled", Params.NOTIFICATION, Cancelled.class),
    INITIALIZED("notifications/initialized", Params.NOTIFICATION, null),
    ROOTS_CHANGED("notifications/roots/list_changed", Params.NOTIFICATION, null),
    PROGRESS("notifications/progress", Params.NOTIFICATION_REQUIRED, null);

    enum Params {
        REQUIRED, OPTIONAL, NOTIFICATION, NOTIFICATION_REQUIRED;

        boolean notification() {
            return this == NOTIFICATION || this == NOTIFICATION_REQUIRED;
        }

        boolean required() {
            return this == REQUIRED || this == NOTIFICATION_REQUIRED;
        }
    }

    private static final Map<String, Method> BY_NAME =
            Arrays.stream(values()).collect(Collectors.toMap(method -> method.wire, Function.identity()));

    final String wire;
    final Params params;
    /** Null when the parameters are not read. */
    final Class<?> type;

    Method(String wire, Params params, Class<?> type) {
        this.wire = wire;
        this.params = params;
        this.type = type;
    }

    /** Null for an unknown method. */
    static Method named(String name) {
        return BY_NAME.get(name);
    }

    @GoStruct("mcp.initializeParamsV2")
    record Initialize(Map<String, Object> _meta, String protocolVersion, @KeepNull Capabilities capabilities,
            @KeepNull Implementation clientInfo) {}

    @GoStruct("mcp.clientCapabilitiesV2")
    record Capabilities(@KeepNull Map<String, Object> experimental, @KeepNull Map<String, Object> extensions,
            @KeepNull Roots roots, @KeepNull Sampling sampling, @KeepNull Elicitation elicitation) {}

    @GoStruct("mcp.RootCapabilities")
    record Roots(boolean listChanged) {}

    @GoStruct("mcp.SamplingCapabilities")
    record Sampling(@KeepNull SamplingContext context, @KeepNull SamplingTools tools) {}

    @GoStruct("mcp.SamplingContextCapabilities")
    record SamplingContext() {}

    @GoStruct("mcp.SamplingToolsCapabilities")
    record SamplingTools() {}

    @GoStruct("mcp.ElicitationCapabilities")
    record Elicitation(@KeepNull FormElicitation form, @KeepNull UrlElicitation url) {}

    @GoStruct("mcp.FormElicitationCapabilities")
    record FormElicitation() {}

    @GoStruct("mcp.URLElicitationCapabilities")
    record UrlElicitation() {}

    @GoStruct("mcp.Implementation")
    record Implementation(String name, String title, String description, String version, String websiteUrl,
            @KeepNull List<Icon> icons) {}

    @GoStruct("mcp.Icon")
    record Icon(String src, String mimeType, @KeepNull List<String> sizes, String theme) {}

    @GoStruct("mcp.PingParams")
    record Ping(@KeepNull Map<String, Object> _meta) {}

    @GoStruct("mcp.ListToolsParams")
    record ListTools(@KeepNull Map<String, Object> _meta, String cursor) {}

    @GoStruct("mcp.CallToolParamsRaw")
    record CallTool(@KeepNull Map<String, Object> _meta, String name, @KeepNull RawJson arguments,
            @KeepNull RawJson inputResponses) {}

    @GoStruct("mcp.ListPromptsParams")
    record ListPrompts(@KeepNull Map<String, Object> _meta, String cursor) {}

    @GoStruct("mcp.GetPromptParams")
    record GetPrompt(@KeepNull Map<String, Object> _meta, @KeepNull Map<String, String> arguments, String name,
            @KeepNull RawJson inputResponses, String requestState) {}

    @GoStruct("mcp.ListResourcesParams")
    record ListResources(@KeepNull Map<String, Object> _meta, String cursor) {}

    @GoStruct("mcp.ListResourceTemplatesParams")
    record ListResourceTemplates(@KeepNull Map<String, Object> _meta, String cursor) {}

    @GoStruct("mcp.ReadResourceParams")
    record ReadResource(@KeepNull Map<String, Object> _meta, String uri, @KeepNull RawJson inputResponses, String requestState) {}

    @GoStruct("mcp.SubscribeParams")
    record Subscribe(@KeepNull Map<String, Object> _meta, String uri) {}

    @GoStruct("mcp.UnsubscribeParams")
    record Unsubscribe(@KeepNull Map<String, Object> _meta, String uri) {}

    @GoStruct("mcpserver.listSkillsParams")
    record ListSkills(@KeepNull Map<String, Object> _meta, String cursor) {}

    @GoStruct("mcpserver.getSkillParams")
    record GetSkill(@KeepNull Map<String, Object> _meta, String uri) {}

    @GoStruct("mcp.CompleteParams")
    record Complete(@KeepNull Map<String, Object> _meta, CompleteArgument argument, @KeepNull CompleteContext context,
            @KeepNull CompleteReference ref) {}

    @GoStruct("mcp.wireCompleteReference")
    record CompleteReference(String type, String name, String uri) {
        /** Null when it refers to a prompt or a resource, as it says. */
        String problem() {
            return switch (type) {
                case "ref/prompt" -> uri.isEmpty() ? null : "reference of type \"ref/prompt\" must not have a URI set";
                case "ref/resource" -> name.isEmpty() ? null : "reference of type \"ref/resource\" must not have a Name set";
                default -> "unrecognized content type " + Quoting.quote(type);
            };
        }
    }

    @GoStruct("mcp.CompleteParamsArgument")
    record CompleteArgument(String name, String value) {}

    @GoStruct("mcp.CompleteContext")
    record CompleteContext(@KeepNull Map<String, String> arguments) {}

    @GoStruct("mcp.SetLoggingLevelParams")
    record SetLevel(@KeepNull Map<String, Object> _meta, String level) {}

    @GoStruct("mcp.SubscriptionsListenParams")
    record Listen(@KeepNull Map<String, Object> _meta, @KeepNull Subscriptions notifications) {}

    @GoStruct("mcp.NotificationSubscriptions")
    record Subscriptions(boolean toolsListChanged, boolean promptsListChanged, boolean resourcesListChanged,
            @KeepNull List<String> resourceSubscriptions) {}

    @GoStruct("mcp.CancelledParams")
    record Cancelled(@KeepNull Map<String, Object> _meta, String reason, @KeepNull Object requestId) {}
}
