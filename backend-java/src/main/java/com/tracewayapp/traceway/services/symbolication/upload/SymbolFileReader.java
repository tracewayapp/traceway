package com.tracewayapp.traceway.services.symbolication.upload;

import com.tracewayapp.traceway.symbolicator.dart.DartSymbols;
import com.tracewayapp.traceway.symbolicator.ios.IosSymbols;
import java.io.IOException;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Reads the identity of an uploaded binary symbol file and refuses one that could not be used later. The message of an
 * {@link IOException} is the text the upload answers with, the same as Go's {@code debug/elf} and {@code debug/macho} give.
 */
@Component
class SymbolFileReader {
    /** The lowercase hex build id note of an ELF file, "" when it has none. */
    String dartBuildId(byte[] elf) throws IOException {
        return DartSymbols.buildId(elf);
    }

    /** The lowercase hex LC_UUID of every slice that has one; at least one. */
    List<String> machOUuids(byte[] machO) throws IOException {
        return IosSymbols.uuids(machO);
    }
}
