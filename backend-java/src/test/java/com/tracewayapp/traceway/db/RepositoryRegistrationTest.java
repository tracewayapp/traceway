package com.tracewayapp.traceway.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.Modules;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.telemetry.store.EndpointRepository;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Every repository interface has an implementation for every storage combination. Modules add hooks as they start and the
 * registry is one per process, so each combination starts in a process of its own.
 */
class RepositoryRegistrationTest {
    private static final String MISSING = "missing: ";
    private static final String PENDING = "pending";

    @ParameterizedTest
    @EnumSource(Storage.class)
    void everyRepositoryIsRegistered(Storage storage, @TempDir Path directory) throws Exception {
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), RepositoryRegistrationTest.class.getName(), storage.name(), directory.toString())
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        assumeTrue(output.lines().noneMatch(PENDING::equals), "no telemetry repository is ported to " + storage + " yet");
        assertEquals(List.of(), output.lines().filter(line -> line.startsWith(MISSING)).toList());
    }

    public static void main(String[] args) throws Exception {
        Storage storage = Storage.valueOf(args[0]);
        Config config = new Config(storage, name -> name.equals("SQLITE_PATH") ? Path.of(args[1], "traceway.db").toString() : "");
        if (storage == Storage.PGCH) {
            Db.install(new Database("main", Dialect.POSTGRES, new HikariDataSource(), Database.TimeText.NATIVE), null, null, storage);
        } else {
            Db.init(config);
        }
        App app = new App(config, new Router());
        for (Module module : Modules.ALL) {
            module.init(app);
        }
        if (Repositories.has(EndpointRepository.class)) {
            repositories().filter(type -> !Repositories.has(type)).map(Class::getName).sorted()
                    .forEach(name -> System.out.println(MISSING + name));
        } else {
            System.out.println(PENDING);
        }
        System.exit(0);
    }

    /** The interfaces with a static {@code get()} that asks the registry, which their class file names. */
    private static Stream<Class<?>> repositories() throws Exception {
        Path classes = Path.of(Repositories.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        try (Stream<Path> files = Files.walk(classes)) {
            return files.filter(file -> file.toString().endsWith(".class") && usesRegistry(file))
                    .map(file -> classes.relativize(file).toString())
                    .map(name -> name.substring(0, name.length() - ".class".length()).replace('/', '.'))
                    .<Class<?>>map(RepositoryRegistrationTest::load)
                    .filter(type -> type.isInterface() && Arrays.stream(type.getDeclaredMethods()).anyMatch(method -> returnsItself(method, type)))
                    .toList().stream();
        } catch (UncheckedIOException e) {
            throw new IOException(e);
        }
    }

    private static boolean usesRegistry(Path file) {
        try {
            return Files.readString(file, StandardCharsets.ISO_8859_1).contains(Repositories.class.getName().replace('.', '/'));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean returnsItself(Method method, Class<?> type) {
        return method.getName().equals("get") && method.getParameterCount() == 0 && method.getReturnType() == type;
    }

    private static Class<?> load(String name) {
        try {
            return Class.forName(name, false, RepositoryRegistrationTest.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }
}
