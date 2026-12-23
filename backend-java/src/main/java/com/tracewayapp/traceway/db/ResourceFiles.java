package com.tracewayapp.traceway.db;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Lists and reads classpath resources packaged from the Go tree (migrations, templates, the dashboard). */
public final class ResourceFiles {
    private ResourceFiles() {}

    private static FileSystem jarFs;

    /** File names (not paths) directly inside a classpath directory, sorted. */
    public static List<String> list(String dir) {
        URL url = ResourceFiles.class.getClassLoader().getResource(dir);
        if (url == null) {
            return List.of();
        }
        try {
            Path path;
            if (url.getProtocol().equals("jar")) {
                synchronized (ResourceFiles.class) {
                    if (jarFs == null) {
                        String spec = url.toString();
                        String jar = spec.substring(0, spec.indexOf("!/"));
                        jarFs = FileSystems.newFileSystem(java.net.URI.create(jar), Map.of());
                    }
                }
                path = jarFs.getPath(dir);
            } else {
                path = Path.of(url.toURI());
            }
            List<String> names = new ArrayList<>();
            try (Stream<Path> s = Files.list(path)) {
                s.forEach(p -> names.add(p.getFileName().toString().replaceAll("/$", "")));
            }
            names.sort(String::compareTo);
            return names;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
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
