package com.tracewayapp.traceway.mcp.text;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rewrites the CLI vocabulary of a markdown text for an agent that has the MCP tools instead:
 *
 * <ul>
 *   <li>a table with a CLI (or File) column next to an MCP column loses the CLI column;</li>
 *   <li>a code span holding a CLI command becomes the tool call, one holding a CLI flag the parameter;</li>
 *   <li>a bash block made only of CLI commands becomes a block of tool calls;</li>
 *   <li>a chunk file name becomes its {@code traceway://knowledge} resource.</li>
 * </ul>
 *
 * What it cannot rewrite (pipelines, shell variables, commands without a tool) stays as it is, for a
 * {@code <!-- mcp -->} block in the source to replace.
 */
final class CliTranslator {
    private static final Pattern CODE_SPAN = Pattern.compile("`([^`\n]+)`");
    private static final Pattern SAME_SPAN = Pattern.compile("`([a-z_]+)( \\{[^`]*\\})?` / `([a-z_]+)`");
    private static final Pattern SAME_PAREN = Pattern.compile("`([a-z_]+)( \\{[^`]*\\})?` \\((?:MCP )?`([a-z_]+)`\\)");
    private static final Set<String> CLI_COLUMNS = Set.of("CLI", "CLI command", "File");
    private static final Set<String> SHELL_FENCES = Set.of("```bash", "```sh", "```");

    /** Shared flags; an empty parameter marks one that only shapes CLI output or confirmation. */
    private static final Map<String, String> GLOBAL_FLAGS = Map.of("project", "project_id", "output", "", "fields", "", "yes", "");

    /** The CLI flags that have a parameter: another tool's flag in the text is left alone. */
    private static final Set<String> PARAMETER_FLAGS = Set.of("since", "from", "to", "recorded-at", "started-at", "page",
            "page-size", "min-severity", "search", "search-type", "order-by", "sort-direction", "include-archived",
            "interval-minutes", "metric-type", "whole-range", "service", "trace-id", "threshold", "aggregation",
            "group-by", "tag", "name", "key", "file", "content-file", "minutes", "archive-issue", "unlink-incident",
            "expected-updated-at", "organization", "incident", "offset-ms", "reason", "title", "mode", "timeframe",
            "expires-in-days", "expires-at", "theme", "status", "project");

    /** The CLI flags without one. */
    private static final Set<String> CLI_ONLY_FLAGS = Set.of("yes", "output", "fields", "url", "profile", "username",
            "password", "password-stdin", "token", "token-stdin", "no-browser", "plan");

    private static final Set<String> SWITCHES = Set.of("include-archived", "whole-range", "archive-issue", "unlink-incident", "yes");

    private static final Map<String, String> RENAMED_FLAGS = Map.of("service", "service_name", "minutes", "duration_minutes",
            "content-file", "content_md", "file", "data", "organization", "organization_id", "incident", "incident_id");

    private final UnaryOperator<String> linkChunks;

    /** @param linkChunks points mentions of chunk files in a line at the resources that serve them */
    CliTranslator(UnaryOperator<String> linkChunks) {
        this.linkChunks = linkChunks;
    }

    /** @param bareFlags whether a bare {@code --flag} span is Traceway's, which it need not be in a hand-written text */
    String toMcp(String text, boolean bareFlags) {
        List<String> lines = Lines.splitAfter(text);
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String trimmed = line.strip();
            if (trimmed.startsWith("```")) {
                int end = i + 1;
                while (end < lines.size() && !lines.get(end).strip().startsWith("```")) {
                    end++;
                }
                if (end >= lines.size()) {
                    lines.subList(i, end).forEach(out::append);
                    break;
                }
                translateBlock(lines.subList(i, end + 1)).forEach(out::append);
                i = end;
            } else if (isTableRow(trimmed) && i + 1 < lines.size() && isTableSeparator(lines.get(i + 1).strip())) {
                int end = i + 2;
                while (end < lines.size() && isTableRow(lines.get(end).strip())) {
                    end++;
                }
                for (String row : dropCliColumn(lines.subList(i, end))) {
                    out.append(translateLine(row, bareFlags));
                }
                i = end - 1;
            } else {
                out.append(translateLine(line, bareFlags));
            }
        }
        return out.toString();
    }

    private String translateLine(String line, boolean bareFlags) {
        return linkChunks.apply(foldRepeats(translateSpans(line, bareFlags)));
    }

    // ---- tables --------------------------------------------------------------------------------------------

    private static boolean isTableRow(String line) {
        return line.startsWith("|") && line.endsWith("|");
    }

    private static boolean isTableSeparator(String line) {
        return isTableRow(line) && line.chars().allMatch(c -> "|-: ".indexOf(c) >= 0);
    }

    /** Splits a row on the pipes between cells, not on an escaped one or one inside a code span. */
    private static List<String> splitRow(String row) {
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean inCode = false;
        for (int i = 0; i < row.length(); i++) {
            char c = row.charAt(i);
            if (c == '\\' && i + 1 < row.length()) {
                cell.append(c).append(row.charAt(++i));
                continue;
            }
            if (c == '|' && !inCode) {
                cells.add(cell.toString());
                cell.setLength(0);
                continue;
            }
            if (c == '`') {
                inCode = !inCode;
            }
            cell.append(c);
        }
        cells.add(cell.toString());
        return cells;
    }

    private static List<String> dropCliColumn(List<String> rows) {
        int drop = -1;
        boolean hasMcp = false;
        List<String> header = splitRow(rows.getFirst().strip());
        for (int i = 0; i < header.size(); i++) {
            String name = header.get(i).strip();
            if (CLI_COLUMNS.contains(name)) {
                drop = i;
            } else if (name.startsWith("MCP")) {
                hasMcp = true;
            }
        }
        if (drop < 0 || !hasMcp) {
            return rows;
        }
        List<String> out = new ArrayList<>(rows.size());
        for (String row : rows) {
            List<String> cells = splitRow(Lines.chomp(row));
            if (drop < cells.size()) {
                cells.remove(drop);
            }
            out.add(String.join("|", cells) + (row.endsWith("\n") ? "\n" : ""));
        }
        return out;
    }

    // ---- code spans ----------------------------------------------------------------------------------------

    private static String translateSpans(String line, boolean bareFlags) {
        return CODE_SPAN.matcher(line).replaceAll(span -> {
            String inner = span.group(1).replace("\\|", "|");
            String translated = inner.startsWith("--") ? (bareFlags ? translateFlag(inner) : null) : translateCommand(inner);
            return Matcher.quoteReplacement(translated == null ? span.group() : "`" + translated + "`");
        });
    }

    /** The parameter a reader passes instead of one bare flag ({@code --since 30d}), or null. */
    private static String translateFlag(String span) {
        List<String> words = ShellWords.split(span);
        if (words == null || words.size() > 2) {
            return null;
        }
        String name = words.getFirst().substring(2);
        String param = PARAMETER_FLAGS.contains(name) ? parameter(name, null) : "";
        if (param.isEmpty()) {
            return null;
        }
        return words.size() == 1 ? param : param + ": " + ToolCall.value(words.get(1));
    }

    private static String parameter(String flag, CliCommand command) {
        if (command != null && command.flags().containsKey(flag)) {
            return command.flags().get(flag);
        }
        if (GLOBAL_FLAGS.containsKey(flag)) {
            return GLOBAL_FLAGS.get(flag);
        }
        if (command == null) {
            if (flag.equals("tag")) {
                return "";
            }
            if (RENAMED_FLAGS.containsKey(flag)) {
                return RENAMED_FLAGS.get(flag);
            }
        }
        return flag.replace('-', '_');
    }

    /**
     * Turns one CLI invocation, with or without the binary name, into a tool call such as
     * {@code get_exception {"hash": "<hash>"}}; null when it is not one or has no tool.
     */
    static String translateCommand(String invocation) {
        List<String> words = ShellWords.split(invocation);
        if (words == null || words.isEmpty()) {
            return null;
        }
        if (isBinary(words.getFirst())) {
            words = words.subList(1, words.size());
        } else if (!CliCommand.NOUNS.contains(words.getFirst())) {
            return null;
        }
        CliCommand command = CliCommand.find(words);
        if (command == null || command.tool().isEmpty()) {
            return null;
        }
        List<String> rest = new ArrayList<>(words.subList(command.path().size(), words.size()));
        ToolCall call = command.tool().equals("query_metrics") ? metricsQuery(rest) : toolCall(command, rest);
        if (call == null) {
            return null;
        }
        command.implied().forEach(call::set);
        return call.isEmpty() ? command.tool() : command.tool() + " " + call.render();
    }

    static boolean isBinary(String word) {
        return word.equals("traceway") || word.equals("traceway-write");
    }

    private static ToolCall toolCall(CliCommand command, List<String> rest) {
        ToolCall call = new ToolCall();
        int next = 0;
        for (int i = 0; i < rest.size(); i++) {
            String word = rest.get(i);
            if (!word.startsWith("--")) {
                List<String> args = command.args();
                boolean surplus = next >= args.size();
                if (surplus && (args.isEmpty() || !args.getLast().endsWith("..."))) {
                    return null;
                }
                String arg = surplus ? args.getLast() : args.get(next++);
                if (arg.endsWith("...")) {
                    call.append(withoutDots(arg), ToolCall.value(withoutDots(word)));
                } else {
                    call.set(arg, ToolCall.value(word));
                }
                continue;
            }
            String name = word.substring(2);
            int eq = name.indexOf('=');
            if (eq >= 0) {
                rest.add(i + 1, name.substring(eq + 1));
                name = name.substring(0, eq);
            }
            boolean hasValue = !SWITCHES.contains(name) && i + 1 < rest.size() && !rest.get(i + 1).startsWith("--");
            String value = hasValue ? rest.get(++i) : "true";
            String param = parameter(name, command);
            if (param.isEmpty()) {
                continue;
            }
            if (!hasValue) {
                call.set(param, "true");
                continue;
            }
            switch (param) {
                case "tags" -> call.append(param, ToolCall.value(value));
                case "tag_filters" -> {
                    if (!addFilter(call, value)) {
                        return null;
                    }
                }
                case "data", "content_md" -> call.set(param, "<" + value + ">");
                default -> call.set(param, ToolCall.value(value));
            }
        }
        return call;
    }

    private static String withoutDots(String word) {
        return word.endsWith("...") ? word.substring(0, word.length() - 3) : word;
    }

    /** {@code metrics query} takes one query in flags; the tool takes a list of queries beside the time range. */
    private static ToolCall metricsQuery(List<String> rest) {
        ToolCall call = new ToolCall();
        ToolCall query = new ToolCall();
        for (int i = 0; i < rest.size(); i++) {
            if (!rest.get(i).startsWith("--")) {
                return null;
            }
            String name = rest.get(i).substring(2);
            if (SWITCHES.contains(name)) {
                call.set(parameter(name, null), "true");
                continue;
            }
            if (++i >= rest.size()) {
                return null;
            }
            String value = rest.get(i);
            switch (name) {
                case "name", "aggregation", "group-by", "promql" -> query.set(name.replace('-', '_'), ToolCall.string(value));
                case "threshold" -> query.set(name, ToolCall.value(value));
                case "tag" -> {
                    if (!addFilter(query, value)) {
                        return null;
                    }
                }
                case "output", "fields" -> { }
                default -> call.set(parameter(name, null), ToolCall.value(value));
            }
        }
        if (!query.isEmpty()) {
            call.set("queries", "[" + query.render() + "]");
        }
        return call;
    }

    private static boolean addFilter(ToolCall call, String filter) {
        int eq = filter.indexOf('=');
        if (eq < 0) {
            return false;
        }
        call.entry("tag_filters", filter.substring(0, eq), ToolCall.string(filter.substring(eq + 1)));
        return true;
    }

    // ---- code blocks ---------------------------------------------------------------------------------------

    /** Rewrites a fenced shell block whose every line is a CLI command or a comment; any other block is kept. */
    private static List<String> translateBlock(List<String> block) {
        if (!SHELL_FENCES.contains(block.getFirst().strip())) {
            return block;
        }
        String fence = block.getFirst();
        String indent = fence.substring(0, fence.length() - fence.replaceFirst("^ +", "").length());
        List<String> commands = joinContinuations(block.subList(1, block.size() - 1));
        if (commands == null) {
            return block;
        }
        List<String> out = new ArrayList<>();
        out.add(indent + "```\n");
        boolean sawCommand = false;
        for (String line : commands) {
            String body = line.strip();
            if (body.isEmpty() || body.startsWith("#")) {
                out.add(line + "\n");
                continue;
            }
            String comment = "";
            int at = body.indexOf(" #");
            if (at >= 0) {
                comment = "  " + body.substring(at).strip();
                body = body.substring(0, at).strip();
            }
            if (!body.startsWith("traceway ") && !body.startsWith("traceway-write ")) {
                return block;
            }
            if (isOffline(body)) {
                continue;
            }
            String call = translateCommand(body);
            if (call == null) {
                return block;
            }
            sawCommand = true;
            out.add(indent + call + comment + "\n");
        }
        if (!sawCommand) {
            return block;
        }
        out.add(block.getLast());
        return out;
    }

    /** Joins lines ending in a backslash; null when the last one does. */
    private static List<String> joinContinuations(List<String> lines) {
        List<String> joined = new ArrayList<>();
        StringBuilder open = new StringBuilder();
        for (String raw : lines) {
            String line = Lines.chomp(raw);
            if (line.endsWith("\\")) {
                open.append(line, 0, line.length() - 1);
            } else {
                joined.add(open + line);
                open.setLength(0);
            }
        }
        return open.isEmpty() ? joined : null;
    }

    private static boolean isOffline(String line) {
        List<String> words = ShellWords.split(line);
        if (words == null || words.size() < 2) {
            return false;
        }
        CliCommand command = CliCommand.find(words.subList(1, words.size()));
        return command != null && command.offline();
    }

    /** Folds {@code `tool {...}` / `tool`} and {@code `tool {...}` (`tool`)}, what a "command / tool" pair becomes. */
    private static String foldRepeats(String line) {
        for (Pattern pattern : List.of(SAME_SPAN, SAME_PAREN)) {
            line = pattern.matcher(line).replaceAll(CliTranslator::foldRepeat);
        }
        return line;
    }

    private static String foldRepeat(MatchResult pair) {
        String arguments = pair.group(2) == null ? "" : pair.group(2);
        return Matcher.quoteReplacement(pair.group(1).equals(pair.group(3)) ? "`" + pair.group(1) + arguments + "`" : pair.group());
    }

    /** Whether a flag belongs to the Traceway CLI, with or without a parameter. */
    static boolean isCliFlag(String name) {
        return PARAMETER_FLAGS.contains(name) || CLI_ONLY_FLAGS.contains(name);
    }
}
