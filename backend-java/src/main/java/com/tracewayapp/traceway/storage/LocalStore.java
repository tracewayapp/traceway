package com.tracewayapp.traceway.storage;

import com.tracewayapp.traceway.util.GoQuote;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/** Objects as files under one directory. A key that would leave it is refused. */
public final class LocalStore implements ObjectStore {
    private final Path base;

    public LocalStore(String directory) throws IOException {
        base = Path.of(directory).toAbsolutePath().normalize();
        try {
            Files.createDirectories(base);
        } catch (IOException e) {
            throw new IOException("failed to create local storage: failed to create base directory: " + e, e);
        }
    }

    /** {@code filepath.IsLocal}: relative, not empty and never above the base, even on the way. */
    private Path resolve(String key) throws IOException {
        int depth = 0;
        boolean local = !key.isEmpty() && !key.startsWith("/") && key.indexOf('\0') < 0;
        for (String part : key.split("/")) {
            if (part.equals("..")) {
                depth--;
            } else if (!part.isEmpty() && !part.equals(".")) {
                depth++;
            }
            local &= depth >= 0;
        }
        if (!local) {
            throw new IOException("storage: key escapes base path: " + GoQuote.quote(key));
        }
        return base.resolve(key).normalize();
    }

    @Override
    public void write(String key, byte[] data) throws IOException {
        Path file = resolve(key);
        try {
            Files.createDirectories(file.getParent());
        } catch (IOException e) {
            throw new IOException("failed to create directory " + file.getParent() + ": " + e, e);
        }
        try {
            Files.write(file, data);
        } catch (IOException e) {
            throw new IOException("failed to write file " + file + ": " + e, e);
        }
    }

    @Override
    public byte[] read(String key) throws IOException {
        Path file = resolve(key);
        try {
            return Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            throw new NotFoundException();
        } catch (IOException e) {
            throw new IOException("failed to read file " + file + ": " + e, e);
        }
    }

    @Override
    public void delete(String key) throws IOException {
        Path file = resolve(key);
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new IOException("failed to delete file " + file + ": " + e, e);
        }
    }
}
