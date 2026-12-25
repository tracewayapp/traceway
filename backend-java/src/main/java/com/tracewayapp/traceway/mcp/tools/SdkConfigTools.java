package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.KeepNull;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.Required;
import com.tracewayapp.traceway.mcp.json.ToolInput;
import com.tracewayapp.traceway.util.Strings;
import java.util.List;
import java.util.Map;

/** Remote SDK configuration rules. */
final class SdkConfigTools {
    private static final String RULES = "/api/sdk-config/rules";

    static final List<Tool> READ = List.of(
            Tool.passThrough("list_sdk_config_rules", Effect.READ, """
                    List ordered OpAMP SDK rules, including conditions, settings and updatedAt. Later matching \
                    rules win. Browser, Flutter, iOS, Android and React Native projects only (SDK 2.x); inspect \
                    before changing collection.""",
                    ProjectIn.class, (call, in) -> call.rawGet(in.path(RULES))),
            Tool.passThrough("preview_sdk_config", Effect.READ, """
                    Evaluate saved OpAMP rules for client attributes and optional instance UID. Returns \
                    effective settings, matched rules, plan limits, config hash and heartbeat interval. \
                    Read-only; this does not prove a client has applied the config.""",
                    Preview.class, SdkConfigTools::preview));

    static final List<Tool> WRITE = List.of(
            Tool.passThrough("create_sdk_config_rule", Effect.ADDITIVE, """
                    Create an OpAMP collection rule, appended after existing rules. Empty conditions targets \
                    every client; later matching rules win. Settings can stream sessions, breadcrumbs and replay \
                    or turn them off. MUTATING: only on the user's request; explain targeting, sampling and \
                    replay masking before saving. Requires agent writes enabled.""",
                    Rule.class, (call, in) -> call.rawPost(in.project.path(RULES), in.body())),
            Tool.passThrough("update_sdk_config_rule", Effect.IDEMPOTENT, """
                    Replace an OpAMP rule's name, conditions and settings; omitted enabled preserves its state. \
                    Read list_sdk_config_rules first, preserve unrelated settings and triggers, and pass its \
                    updatedAt as expected_updated_at. A stale edit fails with 409. MUTATING: affects matching \
                    clients on the next poll.""",
                    UpdateRule.class, SdkConfigTools::update),
            Tool.passThrough("delete_sdk_config_rule", Effect.DESTRUCTIVE, """
                    Delete an OpAMP rule. Earlier rules and SDK defaults take over, which may increase or reduce \
                    collection. MUTATING: only when requested; prefer disabling via update when temporary.""",
                    RuleId.class, SdkConfigTools::delete),
            Tool.passThrough("reorder_sdk_config_rules", Effect.IDEMPOTENT, """
                    Set OpAMP rule evaluation order. Include every project rule id exactly once; later matching \
                    rules win. MUTATING: inspect existing rules and explain precedence changes first.""",
                    ReorderRules.class, SdkConfigTools::reorder));

    private SdkConfigTools() {}

    @ToolInput
    @GoStruct("mcpserver.previewSDKConfigIn")
    record Preview(
            @Embedded ProjectIn project,
            @Description("""
                    Client attributes such as service.version, deployment.environment.name, user.id or \
                    session.id. {} previews an anonymous client.""")
            @Required Map<String, String> attributes,
            @Description("Client instance UUID (service.instance.id), used for sticky rollout evaluation.")
            String instanceUid) {}

    private static Map<String, Object> preview(ToolCall call, Preview in) throws ToolException, ApiException {
        return call.rawPost(in.project.path("/api/sdk-config/preview"),
                new Fields().set("attributes", in.attributes).setUnlessEmpty("instanceUid", in.instanceUid));
    }

    @ToolInput
    @GoStruct("mcpserver.sdkRuleIn")
    record Rule(
            @Embedded ProjectIn project,
            @Description("Rule name, required.") @Required String name,
            @Description("Defaults true on create; omitted on update preserves state.") @KeepNull Boolean enabled,
            @Description("""
                    Targeting document; {} matches every client. Use all: [{key, op, value}] and rollout: \
                    {percent: 0..100, by: instance or an attribute key}.""")
            @Required Map<String, Object> conditions,
            @Description("""
                    Partial SDK settings document (schemaVersion 1): enabled kill switch; signals modes \
                    off/buffer/stream and sampleRate 0..1; sessions enabled/baselineSampleRate; replay \
                    mode/sessionSampleRate/maskAllInputs, captureMode video or wireframe (Flutter only, \
                    overrides the app's screenCaptureMode), and images off, wifi or always (browser, Flutter, \
                    Android and iOS: what a replay shows of pictures); buffer; triggers. A recording trigger \
                    step is {match: {event: {type, value}}} with type click, hover, navigation or log: in a \
                    browser project the value is a CSS selector or a URL path, in a Flutter project a widget \
                    selector (#pay is Key('pay') or a Semantics identifier) or a route name, in an Android \
                    project a view selector (#pay is R.id.pay or a Compose testTag) or a screen path \
                    (/CheckoutActivity), in an iOS project a view selector (#pay is an accessibilityIdentifier) \
                    or a screen path (/CheckoutViewController). Read traceway://knowledge/sdk-configuration \
                    before writing one. Server-owned captures and limits are forbidden.""")
            @Required Map<String, Object> settings) {
        Fields body() throws ToolException {
            if (Strings.trimSpace(name).isEmpty() || conditions == null || settings == null) {
                throw ToolException.usage("name, conditions and settings are required; use {} conditions for all clients");
            }
            Fields body = new Fields().set("name", name).set("conditions", conditions).set("settings", settings);
            return enabled == null ? body : body.set("enabled", enabled);
        }
    }

    @ToolInput
    @GoStruct("mcpserver.updateSDKRuleIn")
    record UpdateRule(
            @Embedded Rule rule,
            @Description("Rule id from list_sdk_config_rules.") @Required long id,
            @Description("Exact updatedAt from the rule read before editing; stale updates fail with 409.")
            @Required String expectedUpdatedAt) {}

    private static Map<String, Object> update(ToolCall call, UpdateRule in) throws ToolException, ApiException {
        String project = in.rule.project.id();
        ToolCall.positive("id", in.id);
        Fields body = in.rule.body();
        try {
            Json.parseTime(in.expectedUpdatedAt);
        } catch (IllegalArgumentException e) {
            throw ToolException.usage("expected_updated_at must be the updatedAt timestamp from list_sdk_config_rules");
        }
        return call.api().raw("PUT", ToolCall.in(project, RULES + "/" + in.id),
                body.set("expectedUpdatedAt", in.expectedUpdatedAt));
    }

    @ToolInput
    @GoStruct("mcpserver.sdkRuleIDIn")
    record RuleId(
            @Embedded ProjectIn project,
            @Description("Rule id from list_sdk_config_rules.") @Required long id) {}

    private static Map<String, Object> delete(ToolCall call, RuleId in) throws ToolException, ApiException {
        String project = in.project.id();
        ToolCall.positive("id", in.id);
        call.api().send("DELETE", ToolCall.in(project, RULES + "/" + in.id), null);
        return Map.of("status", "deleted", "id", in.id);
    }

    @ToolInput
    @GoStruct("mcpserver.reorderSDKRulesIn")
    record ReorderRules(
            @Embedded ProjectIn project,
            @Description("Every rule id exactly once, in evaluation order; later matching rules win.")
            @Required List<Long> ids) {}

    private record RuleOrder(@KeepNull List<Long> ids) {}

    private record Reordered(String status, @KeepNull List<Long> ids) {}

    private static Reordered reorder(ToolCall call, ReorderRules in) throws ToolException, ApiException {
        String path = in.project.path(RULES + "/reorder");
        for (long id : in.ids == null ? List.<Long>of() : in.ids) {
            ToolCall.positive("ids", id);
        }
        call.api().send("PUT", path, new RuleOrder(in.ids));
        return new Reordered("reordered", in.ids);
    }
}
