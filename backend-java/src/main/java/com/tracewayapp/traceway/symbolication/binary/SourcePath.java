package com.tracewayapp.traceway.symbolication.binary;

import java.util.ArrayList;
import java.util.List;

/** Puts the directory and the name of a source file together. Either can be a Unix or a Windows path. */
final class SourcePath {
    private SourcePath() {}

    static boolean isAbsolute(String path) {
        int at = driveLength(path);
        return at < path.length() && isSlash(path.charAt(at));
    }

    static String join(String directory, String name) {
        if (directory.isEmpty()) {
            return name;
        }
        int driveLength = driveLength(directory);
        String rest = directory.substring(driveLength);
        if (driveLength == 0) {
            return rest.isEmpty() ? clean(name) : clean(name.isEmpty() ? rest : rest + "/" + name);
        }
        String drive = directory.substring(0, driveLength);
        String nameDrive = name.substring(0, driveLength(name));
        String file = name.substring(nameDrive.length());
        if (!nameDrive.isEmpty() && !drive.equalsIgnoreCase(nameDrive)) {
            return name;
        }
        if (!rest.isEmpty() && !isSlash(rest.charAt(rest.length() - 1))) {
            rest += rest.charAt(0) == '/' ? "/" : "\\";
        }
        return drive + rest + file;
    }

    private static boolean isSlash(char c) {
        return c == '/' || c == '\\';
    }

    /** The length of a drive letter with its colon, or of the server and share of a network path. */
    private static int driveLength(String path) {
        if (path.length() >= 2 && path.charAt(1) == ':' && isLetter(path.charAt(0))) {
            return 2;
        }
        if (path.length() > 3 && isSlash(path.charAt(0)) && isSlash(path.charAt(1))) {
            int server = nextSlash(path, 2);
            int share = server > 2 ? nextSlash(path, server + 1) : -1;
            if (share > server) {
                return share;
            }
        }
        return 0;
    }

    private static boolean isLetter(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private static int nextSlash(String path, int from) {
        for (int i = from; i < path.length(); i++) {
            if (isSlash(path.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    /** The shortest path that means the same, as Go's {@code path.Clean} makes it. */
    static String clean(String path) {
        boolean rooted = path.startsWith("/");
        List<String> parts = new ArrayList<>();
        for (String part : path.split("/")) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (!part.equals("..")) {
                parts.add(part);
            } else if (!parts.isEmpty() && !parts.getLast().equals("..")) {
                parts.removeLast();
            } else if (!rooted) {
                parts.add(part);
            }
        }
        String joined = String.join("/", parts);
        return rooted ? "/" + joined : joined.isEmpty() ? "." : joined;
    }
}
