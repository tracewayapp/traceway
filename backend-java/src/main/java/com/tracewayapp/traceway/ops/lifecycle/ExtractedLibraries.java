package com.tracewayapp.traceway.ops.lifecycle;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The native libraries the database drivers unpacked into the temporary directory. The drivers leave removing them to the end of
 * the JVM; without that, every start would leave tens of megabytes behind.
 */
final class ExtractedLibraries {
    private static final Path MAPPINGS = Path.of("/proc/self/maps");

    private ExtractedLibraries() {}

    static void delete() {
        if (!Files.isReadable(MAPPINGS)) {
            return;
        }
        try {
            for (Path library : unpacked(Files.readAllLines(MAPPINGS), Path.of(System.getProperty("java.io.tmpdir")))) {
                Files.deleteIfExists(library);
                // sqlite-jdbc marks a library in use with a file next to it.
                Files.deleteIfExists(library.resolveSibling(library.getFileName() + ".lck"));
            }
        } catch (IOException e) {
            // They stay behind.
        }
    }

    /** The libraries this process has loaded from the directory. */
    static List<Path> unpacked(List<String> mappings, Path directory) {
        return mappings.stream()
                .filter(line -> line.indexOf('/') > 0 && line.endsWith(".so"))
                .map(line -> Path.of(line.substring(line.indexOf('/'))))
                .filter(path -> directory.equals(path.getParent()))
                .distinct()
                .toList();
    }
}
