package com.tracewayapp.traceway.services.sdkconfig.document;

import com.tracewayapp.traceway.util.Strings;

/**
 * A case-insensitive wildcard match ({@code *} any run, {@code ?} one character), the algorithm the SDK runs for trigger
 * conditions. It keeps one point to backtrack to, so it cannot blow up the way a regular expression can.
 */
final class Glob {
    private Glob() {}

    static boolean matches(String value, String pattern) {
        int[] text = Strings.toLower(value).codePoints().toArray();
        int[] glob = Strings.toLower(pattern).codePoints().toArray();
        int at = 0;
        int next = 0;
        int star = -1;
        int mark = 0;
        while (at < text.length) {
            if (next < glob.length && (glob[next] == '?' || glob[next] == text[at])) {
                at++;
                next++;
            } else if (next < glob.length && glob[next] == '*') {
                star = next++;
                mark = at;
            } else if (star >= 0) {
                next = star + 1;
                at = ++mark;
            } else {
                return false;
            }
        }
        while (next < glob.length && glob[next] == '*') {
            next++;
        }
        return next == glob.length;
    }
}
