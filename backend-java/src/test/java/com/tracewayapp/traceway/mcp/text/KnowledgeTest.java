package com.tracewayapp.traceway.mcp.text;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.db.ResourceFiles;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** The tables of {@code cli/pkg/mcpserver/knowledge/flavor_test.go} and {@code cli/pkg/skills}. */
class KnowledgeTest {
    private static List<String> chunks() {
        List<String> names = new ArrayList<>();
        for (String directory : List.of("", "learn/")) {
            ResourceFiles.list("mcp/knowledge/" + directory).stream()
                    .filter(file -> file.endsWith(".md")).map(file -> directory + file).forEach(names::add);
        }
        return names;
    }

    @Test
    void everyChunkAndSkillRendersWithoutMarkers() {
        assertTrue(chunks().size() > 30, "packaged chunks");
        Stream<String> skills = Skill.all().stream().flatMap(skill -> skill.files().stream()).map(Skill.File::content);
        Stream.concat(chunks().stream().map(Knowledge::chunk), skills).forEach(text -> {
            assertFalse(text.isBlank());
            for (String mark : List.of("<!-- cli -->", "<!-- mcp -->", "<!-- end -->", "{{include")) {
                assertFalse(text.contains(mark), mark);
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<!-- cli -->\na\n",
            "<!-- end -->\n",
            "<!-- mcp -->\na\n<!-- mcp -->\n<!-- end -->\n",
            "<!-- cli -->\n<!-- cli -->\n<!-- end -->\n"})
    void malformedMarkersAreRefused(String text) {
        assertThrows(IllegalArgumentException.class, () -> Flavor.MCP.select(text));
    }

    @Test
    void markersSelectTheFlavor() {
        assertEquals("a\nc\nd\n", Flavor.MCP.select("a\n<!-- cli -->\nb\n<!-- mcp -->\nc\n<!-- end -->\nd\n"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '~', quoteCharacter = '\0', value = {
            "traceway exceptions show <hash> --page-size 5~get_exception {\"hash\": \"<hash>\", \"page_size\": 5}",
            "exceptions list --since 7d --search \"<text>\" --include-archived~list_exceptions {\"since\": \"7d\", \"search\": \"<text>\", \"include_archived\": true}",
            "traceway logs query --service checkout-api --min-severity 17 --output json~query_logs {\"service_name\": \"checkout-api\", \"min_severity\": 17}",
            "traceway metrics query --name system.cpu.utilization --tag state=idle --aggregation min --since 24h~query_metrics {\"since\": \"24h\", \"queries\": [{\"name\": \"system.cpu.utilization\", \"tag_filters\": {\"state\": \"idle\"}, \"aggregation\": \"min\"}]}",
            "traceway metrics query --promql 1 --since 1h~query_metrics {\"since\": \"1h\", \"queries\": [{\"promql\": \"1\"}]}",
            "traceway metrics query --name m --threshold 200~query_metrics {\"queries\": [{\"name\": \"m\", \"threshold\": 200}]}",
            "traceway-write exceptions archive <hash>... --yes~archive_exceptions {\"hashes\": [\"<hash>\"]}",
            "alerts disable 7~set_notification_rule_enabled {\"id\": 7, \"enabled\": false}",
            "alerts snooze <id> --minutes 60~snooze_notification_rule {\"id\": \"<id>\", \"duration_minutes\": 60}",
            "traceway-write schedules delete-override 4 9 --organization 1 --yes~delete_oncall_override {\"id\": 4, \"child_id\": 9, \"organization_id\": 1}",
            "traceway-write slos create --file slo.json --yes~create_slo {\"data\": <slo.json>}",
            "traceway-write dashboards embed 42 --tag account_id=acme --expires-in-days 3~create_dashboard_embed {\"id\": 42, \"tag_filters\": {\"account_id\": \"acme\"}, \"expires_in_days\": 3}",
            "traceway projects list~list_projects"})
    void commandsBecomeToolCalls(String command, String call) {
        assertEquals(call, CliTranslator.translateCommand(command));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "traceway login --url https://x",
            "traceway projects use <id>",
            "traceway exceptions show $HASH --output json | jq .",
            "traceway slos validate create --file slo.json",
            "git log --since 1h",
            "traceway endpoints list [--search S]"})
    void otherCommandsStay(String command) {
        assertNull(CliTranslator.translateCommand(command));
    }

    @Test
    void tablesBlocksAndLinksAreRewritten() {
        assertEquals("""
                | Task | MCP tool |
                |---|---|
                | List | `list_notification_rules` |

                ```
                list_pages  # open pages
                ```

                See `traceway://knowledge/learn/rum` and `traceway://knowledge/performance`; keep `--obfuscate` and `git log --since 1h`.
                """, Knowledge.translate("""
                | Task | CLI | MCP tool |
                |---|---|---|
                | List | `traceway alerts list` | `list_notification_rules` |

                ```bash
                traceway pages list   # open pages
                ```

                See [rum.md](rum.md) and `performance.md`; keep `--obfuscate` and `git log --since 1h`.
                """));
    }

    @Test
    void theToolMapPairsCommandsAsTheDictionaryDoes() {
        Pattern row = Pattern.compile("^\\| *(`[^|]*`[^|]*)\\| *(`[^|]*`[^|]*)\\|");
        Pattern span = Pattern.compile("`([^`]+)`");
        int pairs = 0;
        for (String line : Knowledge.chunk("tool-map.md").split("\n")) {
            Matcher columns = row.matcher(line.replace("\\|", "/"));
            if (!columns.find()) {
                continue;
            }
            List<String> tools = span.matcher(columns.group(2)).results().map(m -> m.group(1)).toList();
            String previous = null;
            for (var found : span.matcher(columns.group(1)).results().toList()) {
                List<String> words = new ArrayList<>(Arrays.asList(found.group(1).trim().split("\\s+")));
                if (CliTranslator.isBinary(words.getFirst())) {
                    words.removeFirst();
                }
                if (!CliCommand.NOUNS.contains(words.getFirst()) && previous != null) {
                    words.addFirst(previous);
                }
                CliCommand command = CliCommand.find(words);
                assertNotNull(command, line);
                previous = command.path().getFirst();
                assertTrue(tools.contains(command.tool()), line);
                pairs++;
            }
        }
        assertTrue(pairs >= 30, "pairs parsed: " + pairs);
    }
}
