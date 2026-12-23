package com.tracewayapp.traceway.symbolication.dart;

/** Shows the source files of packages the way Dart code imports them. */
final class DartPaths {
    private static final String LIB = "lib/";

    private DartPaths() {}

    static String shorten(String path) {
        String shortened = fromPackageCache(path);
        if (shortened == null) {
            shortened = fromPackagesDirectory(path);
        }
        if (shortened != null) {
            return shortened;
        }
        int lib = path.startsWith("/") ? path.lastIndexOf("/lib/") : -1;
        if (lib < 0) {
            return path;
        }
        int directory = path.lastIndexOf('/', lib - 1);
        return path.substring(directory >= 0 ? directory : lib);
    }

    private static String after(String text, String mark) {
        int at = text == null ? -1 : text.indexOf(mark);
        return at < 0 ? null : text.substring(at + mark.length());
    }

    /** {@code .../packages/<package>/lib/<file>} */
    private static String fromPackagesDirectory(String path) {
        return inPackage(after(path, "/packages/"), false);
    }

    /** {@code .../hosted/<server>/<package>-<version>/lib/<file>} */
    private static String fromPackageCache(String path) {
        return inPackage(after(after(path, "/hosted/"), "/"), true);
    }

    private static String inPackage(String path, boolean versioned) {
        String file = after(path, "/");
        if (file == null || !file.startsWith(LIB)) {
            return null;
        }
        String name = path.substring(0, path.indexOf('/'));
        int version = name.indexOf('-');
        if (versioned && version < 0) {
            return null;
        }
        name = versioned ? name.substring(0, version) : name;
        return name.isEmpty() ? null : "package:" + name + "/" + file.substring(LIB.length());
    }
}
