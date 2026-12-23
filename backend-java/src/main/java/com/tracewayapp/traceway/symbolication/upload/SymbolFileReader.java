package com.tracewayapp.traceway.symbolication.upload;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Reads the identity of an uploaded binary symbol file and refuses one that could not be used later. The symbolication
 * domain installs it, since it owns the ELF, Mach-O and DWARF parsers. The message of an {@link IOException} is the text
 * the upload answers with, the same as Go's {@code debug/elf} and {@code debug/macho} give.
 */
public interface SymbolFileReader {
    AtomicReference<SymbolFileReader> INSTALLED = new AtomicReference<>();

    static SymbolFileReader get() {
        SymbolFileReader reader = INSTALLED.get();
        if (reader == null) {
            throw new IllegalStateException("no SymbolFileReader is installed");
        }
        return reader;
    }

    static void install(SymbolFileReader reader) {
        INSTALLED.set(reader);
    }

    /** {@code dart.ReadBuildID}: the lowercase hex build id note of an ELF file, "" when it has none. */
    String dartBuildId(byte[] elf) throws IOException;

    /** {@code ios.ReadUUIDs}: the lowercase hex LC_UUID of every slice that has one; at least one. */
    List<String> machOUuids(byte[] machO) throws IOException;
}
