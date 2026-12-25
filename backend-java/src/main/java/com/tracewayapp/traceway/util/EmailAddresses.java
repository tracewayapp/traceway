package com.tracewayapp.traceway.util;

import com.google.re2j.Pattern;

/** Which texts are email addresses, by the rules of the validator that Go's server uses. */
public final class EmailAddresses {
    private static final String INTERNATIONAL = "\\x{00A0}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFEF}";
    private static final String ATOM = "[a-zA-Z0-9!#$%&'*+\\-/=?^_`{|}~" + INTERNATIONAL + "]+";
    private static final String FOLDED_SPACE = "(?:(?:[ \\t]*\\r\\n)?[ \\t]+)?";
    private static final String QUOTED =
            "\"(?:" + FOLDED_SPACE + "[\\x01-\\x09\\x0b-\\x7f" + INTERNATIONAL + "])*" + FOLDED_SPACE + "\"";
    private static final String LETTER = "[a-zA-Z" + INTERNATIONAL + "]";
    private static final String LETTER_OR_DIGIT = "[a-zA-Z0-9" + INTERNATIONAL + "]";
    private static final String WITHIN = "[a-zA-Z0-9.~" + INTERNATIONAL + "-]*";
    private static final String LABEL = LETTER_OR_DIGIT + "(?:" + WITHIN + LETTER_OR_DIGIT + ")?";
    private static final String LAST_LABEL = LETTER + "(?:" + WITHIN + LETTER + ")?";

    /** RE2, because the stack of {@code java.util.regex} does not hold an address of some thousand characters. */
    private static final Pattern ADDRESS = Pattern.compile(
            "(?:" + ATOM + "(?:\\." + ATOM + ")*|" + QUOTED + ")@(?:" + LABEL + "\\.)+" + LAST_LABEL + "\\.?");

    private EmailAddresses() {}

    public static boolean isValid(String text) {
        return ADDRESS.matcher(text).matches();
    }
}
