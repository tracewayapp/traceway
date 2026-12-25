package com.tracewayapp.traceway.db;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ResourceFilesTest {
    /** The server runs from a jar, where resources are found in another way than in the directories tests run from. */
    @Test
    void listsWhatAJarHolds(@TempDir Path directory) throws IOException {
        Path jar = directory.resolve("app.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (String name : List.of("listed/", "listed/b.md", "listed/a.md", "listed/deeper/", "listed/deeper/c.md")) {
                out.putNextEntry(new JarEntry(name));
            }
        }
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        try (URLClassLoader loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, before)) {
            thread.setContextClassLoader(loader);
            assertEquals(ResourceFiles.list("listed"), ResourceFiles.list("listed/"));
            assertEquals(List.of("a.md", "b.md"), ResourceFiles.list("listed/").stream().filter(name -> name.endsWith(".md")).toList());
            assertEquals(List.of("c.md"), ResourceFiles.list("listed/deeper/"));
            assertEquals(List.of(), ResourceFiles.list("missing"));
        } finally {
            thread.setContextClassLoader(before);
        }
    }
}
