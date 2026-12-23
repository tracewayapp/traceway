package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.Required;
import com.tracewayapp.traceway.mcp.json.ToolInput;
import com.tracewayapp.traceway.util.Uuids;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * AI SRE, the agent of Traceway Cloud that investigates new errors and opens tested fixes on GitHub. Only a Cloud
 * instance offers these tools; the setup (GitHub, Slack, a card) stays in the dashboard.
 */
final class SreTools {
    static final List<Tool> READ = List.of(
            Tool.of("get_ai_sre", Effect.READ, """
                    Traceway Cloud's AI SRE agent for the project's organization: whether it is on, what it is \
                    working on now (each investigation and its step), this month's spend against the monthly \
                    maximum (cents), free bug fixes left, the price of a bug fix and of a Slack answer, the \
                    Slack channel, and which repository each project is fixed in (empty repository: not \
                    watched). Organization admins only. Setup (GitHub, Slack, a card) happens on pageUrl in the \
                    dashboard.""",
                    ProjectIn.class, SREStatus.class, SreTools::status),
            Tool.of("list_ai_sre_reports", Effect.READ, """
                    AI SRE investigations in the project's organization, newest first: the issue hash, status \
                    (queued, running, completed, failed, canceled), outcome (pull_request or issue), the fix's \
                    title and its GitHub link. Failed and canceled investigations are not charged.""",
                    ListReports.class, SREReportsPage.class, SreTools::reports));

    /** An investigation that is done can be started again, and billed again. */
    static final List<Tool> WRITE = List.of(
            Tool.of("investigate_issue", Effect.ADDITIVE, """
                    Ask Traceway Cloud's AI SRE agent to investigate an issue by its exception hash: it finds \
                    the cause in the project's GitHub repository and opens a draft pull request whose fix passed \
                    the repository's tests, or a GitHub issue with the suggested change. MUTATING and billed \
                    after the organization's free bug fixes (see get_ai_sre). Only call when the user asked for \
                    an investigation. The project must be connected to a repository on the AI SRE page.""",
                    Investigate.class, InvestigateResult.class, SreTools::investigate),
            Tool.of("set_ai_sre_enabled", Effect.IDEMPOTENT, """
                    Turn Traceway Cloud's AI SRE agent on or off for the project's organization. MUTATING. Off \
                    pauses it and keeps its billing; on resumes it, or subscribes the add-on with the card the \
                    organization already has with Stripe. Without a card nothing is charged: the result's url is \
                    the dashboard page where a person adds one. Only call when the user asked to turn it on or \
                    off.""",
                    SetEnabled.class, SRESwitchResult.class, SreTools::setEnabled),
            Tool.of("set_ai_sre_monthly_limit", Effect.IDEMPOTENT, """
                    Set the most Traceway Cloud's AI SRE agent may bill the organization in a month, in US \
                    dollars. MUTATING. When it is reached, AI SRE stops until the next billing month. Only call \
                    with an amount the user gave.""",
                    SetLimit.class, LimitResult.class, SreTools::setLimit));

    private SreTools() {}

    record SREStatus(
            long organizationId,
            boolean on,
            @Description("""
                    on, off (switched off by an admin), or not_enabled (never turned on, or its free bug fixes \
                    are used)""")
            String state,
            @Description("on only for its free bug fixes: once they are used it stops until the add-on is turned on")
            @OmitEmpty boolean freeOnly,
            long freeFixesLeft,
            long monthSpentCents,
            long monthlyMaxCents,
            @OmitEmpty @Nullable OffsetDateTime monthResets,
            long bugFixCents,
            long slackAnswerCents,
            @OmitEmpty String slackChannel,
            List<SREWatch> projects,
            List<SREWork> working,
            String pageUrl) {}

    record SREWork(
            String issue,
            String subject,
            String projectName,
            @Description("Waiting to start, Finding the cause, Testing the fix, or Opening the fix on GitHub")
            String step,
            OffsetDateTime started) {}

    record SREWatch(
            String projectId,
            String name,
            @OmitEmpty String repository,
            boolean pullRequests) {}

    private static SREStatus status(ToolCall call, ProjectIn in) throws ToolException, ApiException {
        String root = root(call, in.id());
        return answer(() -> call.api().get(root + "/status", SREStatus.class));
    }

    @ToolInput
    @GoStruct("mcpserver.sreReportsIn")
    record ListReports(
            @Embedded ProjectIn project,
            @Embedded PageIn paging) {}

    record SREReportsPage(
            List<SREReport> runs,
            long total,
            long page,
            long pageSize) {}

    record SREReport(
            String id,
            String project,
            String projectName,
            String issue,
            String subject,
            String source,
            String status,
            String phase,
            @OmitEmpty String step,
            String outcome,
            String title,
            String url,
            OffsetDateTime created,
            @Nullable OffsetDateTime completed) {}

    private static SREReportsPage reports(ToolCall call, ListReports in) throws ToolException, ApiException {
        PageIn.Page page = in.paging.resolve();
        String root = root(call, in.project.id());
        return answer(() -> call.api().get(root + "/runs?page=" + page.page() + "&pageSize=" + page.pageSize(), SREReportsPage.class));
    }

    @ToolInput
    @GoStruct("mcpserver.investigateIn")
    record Investigate(
            @Embedded ProjectIn project,
            @Description("The issue's exception group hash: 16 hex characters.") @Required String hash) {}

    record InvestigateResult(
            String status,
            String investigationId,
            String message) {}

    record Started(String id) {}

    private static InvestigateResult investigate(ToolCall call, Investigate in) throws ToolException, ApiException {
        if (!ExceptionTools.HASH.matcher(in.hash).matches()) {
            throw ToolException.usage("hash must be an exception group hash: 16 lowercase hex characters");
        }
        String project = in.project.id();
        String path = ToolCall.in(project, root(call, project) + "/projects/" + ToolCall.segment(project) + "/investigate");
        // The id makes a retried request start one investigation.
        Map<String, Object> body = GoJson.h("issue", in.hash, "requestID", Uuids.random());
        Started started = answer(() -> call.api().post(path, body, Started.class));
        return new InvestigateResult("started", started.id,
                "Successfully started the Investigation. Its pull request or GitHub issue appears in the AI SRE reports in a few minutes.");
    }

    @ToolInput
    @GoStruct("mcpserver.sreEnabledIn")
    record SetEnabled(
            @Embedded ProjectIn project,
            @Description("true turns AI SRE on, false turns it off.") @Required boolean enabled) {}

    record SRESwitchResult(
            boolean on,
            String message,
            @OmitEmpty String url) {}

    private static SRESwitchResult setEnabled(ToolCall call, SetEnabled in) throws ToolException, ApiException {
        String project = in.project.id();
        String path = ToolCall.in(project, root(call, project) + "/switch");
        return answer(() -> call.api().post(path, GoJson.h("enabled", in.enabled), SRESwitchResult.class));
    }

    @ToolInput
    @GoStruct("mcpserver.sreLimitIn")
    record SetLimit(
            @Embedded ProjectIn project,
            @Description("The monthly maximum in US dollars, 0 to 100000.") @Required double dollars) {}

    record LimitResult(
            long monthlyMaxCents,
            String message) {}

    private static LimitResult setLimit(ToolCall call, SetLimit in) throws ToolException, ApiException {
        if (in.dollars < 0 || in.dollars > 100000) {
            throw ToolException.usage("dollars must be between 0 and 100000");
        }
        String project = in.project.id();
        String path = ToolCall.in(project, root(call, project));
        // A maximum is never raised, so it is rounded down; the margin keeps 0.29 from reading as 28.999 cents.
        long cents = (long) Math.floor(in.dollars * 100 + 1e-6);
        Object stored = answer(() -> call.api().raw("PUT", path, GoJson.h("monthlyMaxCents", cents))).get("monthlyMaxCents");
        long maximum = stored instanceof Double value ? value.longValue() : 0;
        return new LimitResult(maximum, "Successfully updated the Monthly Maximum to $"
                + String.format(Locale.ROOT, "%.2f", maximum / 100.0));
    }

    /** AI SRE is set up per organization, which is found through the project. */
    private static String root(ToolCall call, String project) throws ApiException {
        return "/api/organizations/" + ProjectTools.organizationOf(call, project) + "/sre";
    }

    private interface Request<T> {
        T send() throws ApiException;
    }

    private static <T> T answer(Request<T> request) throws ApiException {
        try {
            return request.send();
        } catch (ApiException e) {
            throw e.asAiSreAnswer();
        }
    }
}
