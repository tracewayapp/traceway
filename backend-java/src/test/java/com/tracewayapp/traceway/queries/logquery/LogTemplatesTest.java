package com.tracewayapp.traceway.queries.logquery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tracewayapp.traceway.queries.template.TemplateException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The cases of Go's template_test.go and of the template functions in syntax_test.go. */
class LogTemplatesTest {
    private static final int MAX_OUTPUT = 64 << 10;
    private static final Map<String, String> DATA = Map.of("v", "héllño", "msg", "a界🚀");

    private static String render(String template, String line) {
        LogTemplates templates = new LogTemplates();
        return templates.render(templates.parse(template), line, 0, DATA);
    }

    @ParameterizedTest
    @CsvSource(delimiterString = " => ", quoteCharacter = '\0', nullValues = "EMPTY", value = {
        "{{trunc 0 .v}} => EMPTY", "{{trunc 2 .v}} => hé", "{{trunc -2 .v}} => ño", "{{trunc 6 .v}} => héllño",
        "{{trunc -6 .v}} => héllño", "{{trunc -99 .v}} => héllño", "{{trunc -1 \"\"}} => EMPTY", "{{trunc -2 \"hello\"}} => lo",
        "{{substr 1 4 \"hello\"}} => ell", "{{.msg | trunc -2}} => 界🚀", "{{.msg | substr 1 3}} => 界🚀", "{{substr 0 2 .v}} => hé",
        "{{substr 1 5 .v}} => éllñ", "{{substr 4 -1 .v}} => ño", "{{substr -1 2 .v}} => hé", "{{substr -1 -1 .v}} => EMPTY",
        "{{substr 4 99 .v}} => ño", "{{substr 2 2 .v}} => EMPTY", "{{substr 6 9 .v}} => EMPTY", "{{substr 7 -1 .v}} => EMPTY",
        "{{substr 3 2 .v}} => EMPTY",
        "{{alignLeft 3 \"語\"}}| => 語  |", "|{{alignRight 3 \"語\"}} => |  語", "{{alignLeft 1 .msg}} => a", "{{alignRight 2 .msg}} => 界🚀",
        "{{regexReplaceAll \"(?P<key>x)\" \"a x b\" \"$$${key}-$0\"}} => a $x-x b",
        "{{regexReplaceAllLiteral \"x\" \"a x b\" \"$0\"}} => a $0 b"
    })
    void functions(String template, String want) {
        assertEquals(want == null ? "" : want, render(template, ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{{__line__ | trunc -32769}}", "{{__line__ | substr 0 32769}}"})
    void truncatedTextIsBoundedInBytes(String template) {
        assertThrows(TemplateException.class, () -> render(template, "é".repeat(32769)));
    }

    @Test
    void replacementsAreBoundedByWhatTheyRender() {
        assertEquals("x".repeat(100), render("{{regexReplaceAll \"(x)x+\" __line__ (repeat 100 \"$1\")}}", "x".repeat(1000)));
        assertThrows(TemplateException.class,
            () -> render("{{regexReplaceAll \"(x+)\" __line__ (repeat 100 \"$1\")}}", "x".repeat(1000)));
        assertThrows(TemplateException.class,
            () -> render("{{regexReplaceAllLiteral \"語\" __line__ \"\"}}", "語".repeat(MAX_OUTPUT + 1)));
        assertThrows(TemplateException.class, () -> render("{{count \"語\" __line__}}", "語".repeat(MAX_OUTPUT + 1)));
    }

    @Test
    void precisionBoundsWhatPrintfRenders() {
        assertEquals("%xx語", render("{{printf \"%%%.1s%.1s%.1s\" __line__ __line__ \"語\"}}", "x".repeat(40000)));
        assertThrows(TemplateException.class, () -> render("{{printf \"%s%s\" __line__ __line__}}", "x".repeat(40000)));
    }
}
