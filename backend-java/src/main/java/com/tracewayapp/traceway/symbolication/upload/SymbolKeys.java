package com.tracewayapp.traceway.symbolication.upload;

import com.tracewayapp.traceway.util.GoStrings;

import java.util.Locale;
import java.util.UUID;
import java.util.function.IntPredicate;

/** The object store keys of uploaded symbol files and of the lookup artifacts ({@code .tw}) built from them. */
public final class SymbolKeys {
    private SymbolKeys() {}

    /** @param fileName as uploaded, or a {@link DebugIds} alias; empty for the project's prefix */
    public static String sourceMap(UUID projectId, String fileName) {
        return "sourcemaps/" + projectId + "/" + fileName;
    }

    public static String androidMapping(UUID projectId, String proguardUuid) {
        return "androidmappings/" + projectId + "/" + normalizeProguardUuid(proguardUuid) + ".txt";
    }

    public static String dartSymbols(UUID projectId, String debugId, String arch) {
        return "dartsymbols/" + projectId + "/" + normalizeDebugId(debugId) + "-" + normalizeDartArch(arch) + ".symbols";
    }

    public static String iosSymbols(UUID projectId, String uuid) {
        return "iossymbols/" + projectId + "/" + normalizeDebugId(uuid) + ".dsym";
    }

    /** The artifact of a stored file: its key with the extension of the upload replaced by {@code .tw}. */
    public static String artifact(String key) {
        for (String extension : new String[] {".map", ".txt", ".symbols", ".dsym"}) {
            if (key.endsWith(extension)) {
                return key.substring(0, key.length() - extension.length()) + ".tw";
            }
        }
        return key + ".tw";
    }

    /** A Dart build id or a Mach-O UUID: its lowercase hex digits. */
    public static String normalizeDebugId(String id) {
        return keep(GoStrings.trimSpace(id).toLowerCase(Locale.ROOT), SymbolKeys::isLowerHex);
    }

    /** Hex digits and dashes, in the case they came in. */
    public static String normalizeProguardUuid(String id) {
        return keep(GoStrings.trimSpace(id), c -> isLowerHex(c) || (c >= 'A' && c <= 'F') || c == '-');
    }

    public static String normalizeDartArch(String arch) {
        String name = GoStrings.trimSpace(arch).toLowerCase(Locale.ROOT);
        return switch (name) {
            case "x86_64", "x64", "amd64" -> "x64";
            case "aarch64", "arm64" -> "arm64";
            case "armv7", "arm" -> "arm";
            case "ia32", "x86", "i386" -> "ia32";
            default -> keep(name, c -> (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_');
        };
    }

    /** Whether the text is one architecture token, so it cannot reach outside its key. */
    public static boolean isValidDartArch(String arch) {
        String name = GoStrings.trimSpace(arch);
        return !name.isEmpty() && name.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '_');
    }

    private static boolean isLowerHex(int c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
    }

    private static String keep(String text, IntPredicate wanted) {
        StringBuilder out = new StringBuilder(text.length());
        text.chars().filter(wanted).forEach(c -> out.append((char) c));
        return out.toString();
    }
}
