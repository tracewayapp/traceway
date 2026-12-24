package com.tracewayapp.traceway.mcp.catalog;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.text.Knowledge;

import com.tracewayapp.traceway.util.GoQuote;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * A prompt with one argument; its JSON is the entry of {@code prompts/list}. The text ends with the playbook the prompt
 * teaches, so the two cannot drift apart.
 */
public record Prompt(List<Argument> arguments, String description, String name, String title,
        @JsonIgnore UnaryOperator<String> text) {

    public record Argument(String name, String description, @OmitEmpty boolean required) {}

    static final List<Prompt> ALL = List.of(
            new Prompt(
                    argument("reference", """
                            The issue to debug: a 16-hex exception hash, a dashboard URL, an error title or message to \
                            search for, or a free-form bug description.""", true),
                    """
                            Resolve an issue reference (hash, dashboard URL, title, or free-form bug description), \
                            investigate it with the Traceway tools, and drive it to root cause.""",
                    "debug_issue", "Debug a Traceway issue to root cause",
                    reference -> """
                            Debug this Traceway issue to root cause: %s

                            Follow this playbook, using the traceway MCP tools (URLs resolve per \
                            traceway://knowledge/url-resolution):

                            %s""".formatted(reference, Knowledge.chunk("debug-flow.md"))),
            new Prompt(
                    argument("target", "The endpoint name or the slowness symptom to investigate.", true),
                    """
                            Quantify a slow endpoint or symptom, pinpoint when it started, localize the cost to a span, \
                            and map it to a known bottleneck.""",
                    "investigate_performance", "Investigate latency or slowness",
                    target -> """
                            Investigate this performance problem: %s

                            First read traceway://knowledge/performance (the authoritative methodology and bottleneck \
                            checklist), then run this loop with the traceway MCP tools:

                            %s""".formatted(target, Knowledge.chunk("performance-flow.md"))),
            new Prompt(
                    argument("notification_text", "The notification body as pasted by the user.", true),
                    """
                            Turn a pasted Traceway notification (email, Slack, or webhook) into the right investigation: \
                            an exception drill-down or a performance analysis.""",
                    "resolve_notification", "Resolve a Traceway alert notification",
                    notification -> """
                            Resolve this Traceway notification and investigate what it reports:

                            ---
                            %s
                            ---

                            Classify and resolve it per this guide, using the traceway MCP tools:

                            %s""".formatted(notification, Knowledge.chunk("notifications.md"))),
            new Prompt(
                    argument("window", "Time window to inspect, like 1h (default) or 24h.", false),
                    "Triage the current state of a project: recent exceptions, error logs, and slow endpoints.",
                    "whats_broken", "What is broken right now",
                    window -> triage(window.isEmpty() ? "1h" : window)));

    private static String triage(String window) {
        return """
                Triage what is broken in the last %s: list recent exceptions ordered by lastSeen, error-severity logs \
                (min_severity 17), and the worst endpoints by impact, then summarize what deserves attention and why. \
                Use the traceway MCP tools with since=%s. These recipes show the shape of each query:

                %s""".formatted(window, GoQuote.quote(window), Knowledge.chunk("query-recipes.md"));
    }

    private static List<Argument> argument(String name, String description, boolean required) {
        return List.of(new Argument(name, description, required));
    }

    public Argument argument() {
        return arguments.getFirst();
    }
}
