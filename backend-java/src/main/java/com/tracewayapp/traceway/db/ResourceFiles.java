package com.tracewayapp.traceway.db;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.springframework.core.io.ClassPathResource;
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

    /** The bytes of a classpath resource; null when there is none, or a directory, which a class loader reads as an empty file. */
    public static byte @Nullable [] read(String path) {
        Resource resource = new ClassPathResource(path, ResourceFiles.class.getClassLoader());
        try {
            return resource.isReadable() ? resource.getContentAsByteArray() : null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
