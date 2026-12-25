package com.tracewayapp.traceway.config;

import com.tracewayapp.traceway.config.DotEnv.SyntaxException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The expected values are what godotenv reads. */
class DotEnvTest {
    private static String value(String text) throws SyntaxException {
        return DotEnv.parse("V=" + text).get("V");
    }

    @Test
    void readsWhatOperatorsWrite() throws SyntaxException {
        assertEquals(Map.of("NAME", "Company SSO", "TOKEN", "new", "YAML", "false", "EXPORTED", "1", "EMPTY", "", "LAST", "x"),
                DotEnv.parse("""
                        # Server
                        NAME=Company SSO
                        TOKEN=old
                        YAML: false
                        TOKEN='new' # rotated
                          export EXPORTED = 1
                        EMPTY=
                        LAST=x"""));
    }

    @Test
    void aCommentNeedsSpaceBeforeIt() throws SyntaxException {
        assertEquals("pa#ss", value("pa#ss # it is"));
        assertEquals("a # b", value("a # b # c"));
        assertEquals("# all", value("# all"));
    }

    @Test
    void onlyVariablesOfTheFileAreReplaced() throws SyntaxException {
        assertEquals("pa$$word", value("pa$$word"));
        assertEquals("-", value("$PATH-"));
        assertEquals("1 1 $A ${B} $lower", DotEnv.parse("A=1\nV=\"$A ${A} \\$A \\${B} $lower\"").get("V"));
        assertEquals("$A", DotEnv.parse("A=1\nV='$A'").get("V"));
    }

    @Test
    void quotesKeepLinesAndEscapes() throws SyntaxException {
        assertEquals("a\nb\nc t\\", value("\"a\nb\\nc \\t\\\\ \"").stripTrailing());
        assertEquals("a\\nb", value("'a\\nb'"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"A=1\nno separator\n", "A=1\nB-C=2", "A=1\nB='open", "A='1'2\n"})
    void aMistakeMakesTheFileVoid(String text) {
        assertThrows(SyntaxException.class, () -> DotEnv.parse(text));
    }
}
