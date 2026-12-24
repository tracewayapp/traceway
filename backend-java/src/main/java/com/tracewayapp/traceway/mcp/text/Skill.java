package com.tracewayapp.traceway.mcp.text;

import com.tracewayapp.traceway.db.ResourceFiles;

import com.tracewayapp.traceway.util.GoStrings;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One published agent skill in its MCP flavor: tool calls instead of commands, no install or login, and links to
 * the server's {@code traceway://knowledge} resources instead of copies of them.
 *
 * @param write only useful with a write credential, so only the write server serves it
 * @param files {@code SKILL.md} first
 */
public record Skill(String name, boolean write, List<File> files) {

    /** @param path relative to the skill */
    public record File(String path, String content) {}

    private static final String BODY = "SKILL.md";
    private static final String SETUP = "mcp/skills/setup/";
    private static final Pattern INCLUDE = Pattern.compile("\\{\\{include \"([^\"]+)\"\\}\\}");

    public static List<Skill> all() {
        return List.of(
                fromTemplate("traceway", false),
                fromTemplate("traceway-learn", false),
                setup(),
                fromTemplate("traceway-write", true));
    }

    private static Skill fromTemplate(String name, boolean write) {
        String template = Flavor.MCP.select(Knowledge.source("mcp/skills/templates/" + name + ".tmpl.md"));
        String text = INCLUDE.matcher(template)
                .replaceAll(include -> Matcher.quoteReplacement(GoStrings.trimRight(Knowledge.chunk(include.group(1)), "\n")));
        if (text.contains("{{include")) {
            throw new IllegalStateException("skill template " + name + " has an include this renderer does not read");
        }
        return new Skill(name, write, List.of(new File(BODY, Knowledge.translate(text))));
    }

    private static Skill setup() {
        List<File> files = new ArrayList<>();
        files.add(setupFile(BODY));
        for (String file : ResourceFiles.list(SETUP)) {
            if (file.endsWith(".md") && !file.equals(BODY)) {
                files.add(setupFile(file));
            }
        }
        return new Skill("traceway-setup", false, List.copyOf(files));
    }

    private static File setupFile(String name) {
        return new File(name, Knowledge.translateHandWritten(applyEdits(name, Knowledge.source(SETUP + name))));
    }

    static String applyEdits(String file, String content) {
        for (Edit edit : SETUP_EDITS) {
            if (!edit.file.equals(file)) {
                continue;
            }
            int at = content.indexOf(edit.old);
            if (at < 0 || content.indexOf(edit.old, at + 1) >= 0) {
                throw new IllegalStateException("traceway-setup/" + file + " must hold this passage exactly once: " + edit.old);
            }
            content = content.replace(edit.old, edit.replacement);
        }
        return content;
    }

    private record Edit(String file, String old, String replacement) {}

    /** Passages of the hand-written setup files that only make sense with the CLI (Go's {@code SetupMCPEdits}). */
    private static final List<Edit> SETUP_EDITS = List.of(
            new Edit("SKILL.md",
                    "5. If the `traceway` CLI is installed, run `traceway login`, select the backend project with `traceway projects use <project-id>` (or pass `--project <project-id>` on every call), then:",
                    "5. With the Traceway MCP server connected, pass the backend project's id (from `list_projects`) as `project_id` on every call:"),
            new Edit("SKILL.md",
                    "Tasks and AI traces have no `list` subcommand, only `show <id>`, so check",
                    "Tasks and AI traces have no list tool, only `get_task` and `get_ai_trace` by id, so check"),
            new Edit("data-model.md",
                    "confirm in the dashboard (or via `traceway` CLI):",
                    "confirm in the dashboard (or with the Traceway MCP tools):"),
            new Edit("data-model.md",
                    "The CLI has `traceway tasks show <taskId> --recorded-at <ts>` for a single run, but no task list command.",
                    "`get_task` reads a single run, but no tool lists tasks."),
            new Edit("data-model.md",
                    "With the `traceway` CLI (`--since` takes relative ranges",
                    "With the Traceway MCP tools (`since` takes relative ranges"),
            new Edit("ai-usage.md",
                    "a dashboard or authenticated CLI read.",
                    "a dashboard or Traceway MCP read."),
            new Edit("ai-usage.md",
                    "or through the `traceway` CLI once the user is logged in.",
                    "or through the Traceway MCP server's read tools."),
            new Edit("ai-usage.md",
                    "with the `traceway` CLI logged in, `traceway ai-traces show <id> --recorded-at <timestamp> --output json` retrieves",
                    "with the Traceway MCP server connected, `traceway ai-traces show <id> --recorded-at <timestamp>` retrieves"));
}
