package com.tracewayapp.traceway.db;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** Lists and reads classpath resources packaged from the Go tree (migrations, templates, the dashboard). */
public final class ResourceFiles {
    private ResourceFiles() {}

    /** File names (not paths) directly inside a classpath directory, sorted. */
    public static List<String> list(String directory) {
        // In a jar nothing matches a pattern with two slashes.
        String files = directory.endsWith("/") ? directory + "*" : directory + "/*";
        try {
            return Stream.of(new PathMatchingResourcePatternResolver().getResources("classpath:" + files))
                    .map(Resource::getFilename).sorted().toList();
        } catch (FileNotFoundException e) {
            return List.of();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The bytes of a classpath resource, or null when it does not exist. */
    public static byte[] read(String path) {
        try (InputStream in = ResourceFiles.class.getClassLoader().getResourceAsStream(path)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
