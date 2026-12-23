package com.tracewayapp.traceway.symbolication.binary;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/** The names Go gives the numbers of an ELF or Mach-O header when it reports a wrong one. */
enum HeaderNames {
    CLASS(Map.of(0L, "ELFCLASSNONE", 1L, "ELFCLASS32", 2L, "ELFCLASS64")),
    ENCODING(Map.of(0L, "ELFDATANONE", 1L, "ELFDATA2LSB", 2L, "ELFDATA2MSB")),
    VERSION(Map.of(0L, "EV_NONE", 1L, "EV_CURRENT")),
    SECTION_TYPE(Map.ofEntries(
            Map.entry(0L, "SHT_NULL"), Map.entry(1L, "SHT_PROGBITS"), Map.entry(2L, "SHT_SYMTAB"),
            Map.entry(3L, "SHT_STRTAB"), Map.entry(4L, "SHT_RELA"), Map.entry(5L, "SHT_HASH"),
            Map.entry(6L, "SHT_DYNAMIC"), Map.entry(7L, "SHT_NOTE"), Map.entry(8L, "SHT_NOBITS"),
            Map.entry(9L, "SHT_REL"), Map.entry(10L, "SHT_SHLIB"), Map.entry(11L, "SHT_DYNSYM"),
            Map.entry(14L, "SHT_INIT_ARRAY"), Map.entry(15L, "SHT_FINI_ARRAY"), Map.entry(16L, "SHT_PREINIT_ARRAY"),
            Map.entry(17L, "SHT_GROUP"), Map.entry(18L, "SHT_SYMTAB_SHNDX"), Map.entry(0x60000000L, "SHT_LOOS"),
            Map.entry(0x6ffffff5L, "SHT_GNU_ATTRIBUTES"), Map.entry(0x6ffffff6L, "SHT_GNU_HASH"),
            Map.entry(0x6ffffff7L, "SHT_GNU_LIBLIST"), Map.entry(0x6ffffffdL, "SHT_GNU_VERDEF"),
            Map.entry(0x6ffffffeL, "SHT_GNU_VERNEED"), Map.entry(0x6fffffffL, "SHT_GNU_VERSYM"),
            Map.entry(0x70000000L, "SHT_LOPROC"), Map.entry(0x7000002aL, "SHT_MIPS_ABIFLAGS"),
            Map.entry(0x7fffffffL, "SHT_HIPROC"), Map.entry(0x80000000L, "SHT_LOUSER"),
            Map.entry(0xffffffffL, "SHT_HIUSER"))),
    COMPRESSION(Map.of(1L, "COMPRESS_ZLIB", 2L, "COMPRESS_ZSTD", 0x60000000L, "COMPRESS_LOOS",
            0x6fffffffL, "COMPRESS_HIOS", 0x70000000L, "COMPRESS_LOPROC", 0x7fffffffL, "COMPRESS_HIPROC")),
    PROCESSOR(Map.of(7L, "Cpu386", 0x01000007L, "CpuAmd64", 12L, "CpuArm", 0x0100000cL, "CpuArm64", 18L, "CpuPpc",
            0x01000012L, "CpuPpc64")),
    FILE_TYPE(Map.of(1L, "Obj", 2L, "Exec", 6L, "Dylib", 8L, "Bundle"));

    private final NavigableMap<Long, String> names;

    HeaderNames(Map<Long, String> names) {
        this.names = new TreeMap<>(names);
    }

    /** The name of the value, or of the closest smaller one and the distance to it. */
    String of(long value) {
        Map.Entry<Long, String> closest = names.floorEntry(value);
        if (closest == null) {
            return Long.toString(value);
        }
        long distance = value - closest.getKey();
        return distance == 0 ? closest.getValue() : closest.getValue() + "+" + distance;
    }

    /** The name as Go prints it where it was asked for a hexadecimal number. */
    String hex(long value) {
        return "0x" + HexFormat.of().formatHex(of(value).getBytes(StandardCharsets.US_ASCII));
    }
}
