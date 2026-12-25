package com.tracewayapp.traceway.symbolicator.ios;

import com.tracewayapp.traceway.services.symbolication.upload.SymbolKeys;
import com.tracewayapp.traceway.symbolicator.Frame;
import com.tracewayapp.traceway.symbolicator.binary.BinaryException;
import com.tracewayapp.traceway.symbolicator.binary.Dwarf;
import com.tracewayapp.traceway.symbolicator.binary.MachOFile;
import com.tracewayapp.traceway.symbolicator.binary.SymbolFlattener;
import com.tracewayapp.traceway.symbolicator.flat.AddressArtifact;
import com.tracewayapp.traceway.util.Quoting;
import com.tracewayapp.traceway.util.Strings;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Locale;

/** The debug information in the dSYM of an iOS app: a Mach-O file, with a part per processor when it is universal. */
public final class IosSymbols {
    private IosSymbols() {}

    /** The UUID of each part that has one. */
    public static List<String> uuids(byte[] dsym) throws BinaryException {
        List<String> uuids = MachOFile.read(dsym).stream().map(MachOFile::uuid).filter(uuid -> !uuid.isEmpty())
                .toList();
        if (uuids.isEmpty()) {
            throw new BinaryException("no Mach-O slice with an LC_UUID");
        }
        return uuids;
    }

    /** Builds the artifact frames are looked up in, from the part with the UUID or else the one for the processor. */
    public static byte[] build(byte[] dsym, String uuid, String arch) throws BinaryException {
        MachOFile file = choose(MachOFile.read(dsym), SymbolKeys.normalizeDebugId(uuid), arch);
        Dwarf dwarf;
        try {
            dwarf = file.dwarf();
        } catch (BinaryException e) {
            throw new BinaryException("reading DWARF: " + e.getMessage());
        }
        return SymbolFlattener.flatten(dwarf, IosSymbols::baseName)
                .build(AddressArtifact.Format.IOS, file.textAddress(), 0, file.uuid());
    }

    private static MachOFile choose(List<MachOFile> files, String uuid, String arch) throws BinaryException {
        for (MachOFile file : files) {
            if (!uuid.isEmpty() && file.uuid().equals(uuid)) {
                return file;
            }
        }
        String wanted = normalizeArch(arch);
        for (MachOFile file : files) {
            if (wanted.isEmpty() || normalizeArch(file.architecture()).equals(wanted)) {
                return file;
            }
        }
        if (files.size() == 1) {
            return files.getFirst();
        }
        throw new BinaryException("no slice matching uuid " + Quoting.quote(uuid) + " / arch " + Quoting.quote(arch)
                + " in dSYM");
    }

    private static String normalizeArch(String arch) {
        return switch (Strings.trimSpace(arch).toLowerCase(Locale.ROOT)) {
            case "arm64e" -> "arm64";
            case "armv7s" -> "arm";
            default -> SymbolKeys.normalizeDartArch(arch);
        };
    }

    private static String baseName(String path) {
        if (path.isEmpty()) {
            return path;
        }
        String name = Strings.trimRight(path, '/');
        return name.isEmpty() ? "/" : name.substring(name.lastIndexOf('/') + 1);
    }

    public static boolean isValid(ByteBuffer artifact) {
        return AddressArtifact.open(AddressArtifact.Format.IOS, artifact).isPresent();
    }

    /** The functions at an offset into the binary, innermost first; empty when the symbols do not cover it. */
    static List<Frame> lookup(ByteBuffer artifact, long offset) {
        return AddressArtifact.open(AddressArtifact.Format.IOS, artifact)
                .map(symbols -> symbols.at(symbols.firstBase() + offset)).orElse(List.of());
    }
}
