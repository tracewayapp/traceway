package com.tracewayapp.traceway.services.retention;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.monitoring.Monitoring;
import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;

/**
 * Removes the files of one directory of the local object store by age, then the directories that leaves empty. The rows that
 * name the files expire on their own; the two are not coupled.
 */
record FileCleanup(String task, Path directory, int days) {
    /** A directory right under the root is not one a store was given for itself. */
    static boolean isDedicated(Path directory) {
        return directory.normalize().getNameCount() >= 2;
    }

    void run() {
        Monitoring.runTask("retention." + task, () -> {
            if (removeOld() == 0) {
                Monitoring.skipTask();
            }
        });
    }

    int removeOld() {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        if (!Files.isDirectory(directory)) {
            Log.errorOnSpan("retention: cleanup path " + directory + " is not a directory", null);
            return 0;
        }
        Sweep sweep = new Sweep(Instant.now().minus(Duration.ofDays(days)));
        try {
            Files.walkFileTree(directory, sweep);
        } catch (IOException e) {
            Log.errorOnSpan("retention: walk " + directory + " failed", e);
        }
        if (sweep.removed > 0) {
            Log.info("Disk cleanup removed %d file(s) older than %d day(s) under %s", sweep.removed, days, directory);
        }
        return sweep.removed;
    }

    private final class Sweep extends SimpleFileVisitor<Path> {
        private final Instant cutoff;
        private int removed;

        Sweep(Instant cutoff) {
            this.cutoff = cutoff;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            if (attributes.lastModifiedTime().toInstant().isBefore(cutoff)) {
                try {
                    Files.delete(file);
                    removed++;
                } catch (IOException e) {
                    Log.errorOnSpan("retention: failed to remove " + file, e);
                }
            }
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException e) {
            Log.errorOnSpan("retention: walk error at " + file, e);
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult postVisitDirectory(Path visited, IOException e) throws IOException {
            if (!visited.equals(directory)) {
                try {
                    Files.delete(visited);
                } catch (DirectoryNotEmptyException stillUsed) {
                    // Something fresh is in it.
                }
            }
            return FileVisitResult.CONTINUE;
        }
    }
}
