package com.tracewayapp.traceway.symbolication.dart;

import com.tracewayapp.traceway.symbolication.Frame;
import com.tracewayapp.traceway.symbolication.binary.BinaryException;
import com.tracewayapp.traceway.symbolication.binary.Dwarf;
import com.tracewayapp.traceway.symbolication.binary.ElfFile;
import com.tracewayapp.traceway.symbolication.binary.SymbolFlattener;
import com.tracewayapp.traceway.symbolication.flat.AddressArtifact;

import java.nio.ByteBuffer;
import java.util.List;

/** The symbol files {@code flutter build --split-debug-info} writes: ELF files with nothing but debug information. */
public final class DartSymbols {
    /** What the offsets of a Dart stack trace are relative to. */
    static final String ISOLATE_SYMBOL = "_kDartIsolateSnapshotInstructions";
    static final String VM_SYMBOL = "_kDartVmSnapshotInstructions";

    private DartSymbols() {}

    private record Parsed(Dwarf dwarf, long isolateBase, long vmBase, String buildId) {}

    private static Parsed parse(byte[] elf) throws BinaryException {
        ElfFile file = named("not an ELF file: ", () -> ElfFile.read(elf));
        Dwarf dwarf = named("reading DWARF: ", file::dwarf);
        long[] bases = named("reading symbols: ", () -> file.symbolValues(ISOLATE_SYMBOL, VM_SYMBOL));
        return new Parsed(dwarf, bases[0], bases[1], file.buildId());
    }

    private interface Step<T> {
        T run() throws BinaryException;
    }

    private static <T> T named(String name, Step<T> step) throws BinaryException {
        try {
            return step.run();
        } catch (BinaryException e) {
            throw new BinaryException(name + e.getMessage());
        }
    }

    /** The build id of a file that can be used, "" when it has none. */
    public static String buildId(byte[] elf) throws BinaryException {
        return parse(elf).buildId;
    }

    /** Builds the artifact frames are looked up in. */
    public static byte[] build(byte[] elf) throws BinaryException {
        Parsed parsed = parse(elf);
        return SymbolFlattener.flatten(parsed.dwarf, DartPaths::shorten)
                .build(AddressArtifact.Format.DART, parsed.isolateBase, parsed.vmBase, parsed.buildId);
    }

    public static boolean isValid(ByteBuffer artifact) {
        return AddressArtifact.open(AddressArtifact.Format.DART, artifact).isPresent();
    }

    /** The functions at the frame, innermost first; empty when the symbols do not cover it. */
    static List<Frame> lookup(ByteBuffer artifact, DartFrame frame) {
        return AddressArtifact.open(AddressArtifact.Format.DART, artifact).map(symbols -> {
            long base = frame.isVm() ? symbols.secondBase() : symbols.firstBase();
            return base == 0 ? List.<Frame>of() : symbols.at(base + frame.offset());
        }).orElse(List.of());
    }
}
