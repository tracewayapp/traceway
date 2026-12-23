package com.tracewayapp.traceway.symbolication.binary;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/** An ELF file, as far as its sections, symbols and debug information go. */
public final class ElfFile {
    private static final int EXECUTABLE = 2;
    private static final long MANY_SECTIONS = 0xFF00;
    private static final int MANY = 0xFFFF;

    private static final int SYMBOLS = 2;
    private static final int STRINGS = 3;
    private static final int RELOCATIONS_WITH_ADDEND = 4;
    private static final int NO_BITS = 8;
    private static final int RELOCATIONS = 9;

    private static final int FLAG_ALLOCATED = 0x2;
    private static final int FLAG_COMPRESSED = 0x800;
    private static final long ZLIB = 1;
    private static final long ZSTD = 2;

    /** Longer than any name that is looked for; many names can share one long text. */
    private static final int MAX_NAME = 256;

    private final Bytes file;
    private final boolean wide;
    private int type;
    private int machine;
    private final List<Section> sections = new ArrayList<>();
    private Symbols symbols;

    private ElfFile(Bytes file, boolean wide) {
        this.file = file;
        this.wide = wide;
    }

    /** @param size how much of the file the section takes, which is less than its data when it is compressed */
    private record Section(String name, int type, int flags, long offset, long size, int link, int info,
            long compression, long unpackedSize) {
        Section named(String newName) {
            return new Section(newName, type, flags, offset, size, link, info, compression, unpackedSize);
        }

        boolean isCompressed() {
            return (flags & FLAG_COMPRESSED) != 0;
        }
    }

    private static BinaryException error(long at, String message) {
        return new BinaryException(message + "in record at byte 0x" + Long.toHexString(at));
    }

    private static BinaryException error(long at, String message, Object value) {
        return error(at, message + " '" + value + "' ");
    }

    public static ElfFile read(byte[] data) throws BinaryException {
        if (data.length < 16) {
            throw error(0, "cannot read ELF identifier", BinaryException.END);
        }
        if (data[0] != 0x7F || data[1] != 'E' || data[2] != 'L' || data[3] != 'F') {
            throw error(0, "bad magic number", "[" + (data[0] & 0xFF) + " " + (data[1] & 0xFF) + " "
                    + (data[2] & 0xFF) + " " + (data[3] & 0xFF) + "]");
        }
        if (data[4] != 1 && data[4] != 2) {
            throw error(0, "unknown ELF class", HeaderNames.CLASS.of(data[4] & 0xFF));
        }
        if (data[5] != 1 && data[5] != 2) {
            throw error(0, "unknown ELF data encoding", HeaderNames.ENCODING.of(data[5] & 0xFF));
        }
        if (data[6] != 1) {
            throw error(0, "unknown ELF version", HeaderNames.VERSION.of(data[6] & 0xFF));
        }
        ElfFile elf = new ElfFile(Bytes.of(data).withOrder(data[5] == 2), data[4] == 2);
        elf.readHeader();
        return elf;
    }

    // ---- headers --------------------------------------------------------------------------------------------

    private void readHeader() throws BinaryException {
        Bytes header = file.read(0, wide ? 64 : 52);
        type = header.uint16(16);
        machine = header.uint16(18);
        // The version is one byte in Go, so only the lowest byte has to match.
        int version = header.int32(20) & 0xFF;
        if (version != 1) {
            throw error(0, "mismatched ELF version", HeaderNames.VERSION.of(version));
        }
        long segmentsAt = header.word(wide ? 32 : 28, wide);
        long sectionsAt = header.word(wide ? 40 : 32, wide);
        int counts = wide ? 54 : 42;
        int segmentBytes = header.uint16(counts);
        long segmentCount = header.uint16(counts + 2);
        int sectionBytes = header.uint16(counts + 4);
        long sectionCount = header.uint16(counts + 6);
        long namesIndex = header.uint16(counts + 8);

        if (sectionsAt < 0) {
            throw error(0, "invalid shoff", sectionsAt);
        }
        if (segmentsAt < 0) {
            throw error(0, "invalid phoff", segmentsAt);
        }
        if (sectionsAt == 0 && sectionCount != 0) {
            throw error(0, "invalid ELF shnum for shoff=0", sectionCount);
        }
        if (sectionCount > 0 && namesIndex >= sectionCount) {
            throw error(0, "invalid ELF shstrndx", namesIndex);
        }
        if (segmentCount > 0 && segmentBytes < (wide ? 56 : 32)) {
            throw error(0, "invalid ELF phentsize", segmentBytes);
        }
        if (sectionsAt > 0 && (sectionCount == 0 || segmentCount == MANY)) {
            Bytes first = readFully(sectionsAt, wide ? 64 : 40);
            long firstType = first.uint32(4);
            if (firstType != 0) {
                throw error(sectionsAt, "invalid type of the initial section", HeaderNames.SECTION_TYPE.of(firstType));
            }
            if (sectionCount == 0) {
                long size = first.word(wide ? 32 : 20, wide);
                if (Long.compareUnsigned(size, MANY_SECTIONS) < 0) {
                    throw error(sectionsAt, "invalid ELF shnum contained in sh_size", sectionCount);
                }
                sectionCount = size;
            }
            if (segmentCount == MANY) {
                long info = first.uint32(wide ? 44 : 28);
                if (info < MANY) {
                    throw error(sectionsAt, "invalid ELF phnum contained in sh_info", info);
                }
                segmentCount = info;
            }
            if (namesIndex == MANY) {
                namesIndex = first.uint32(wide ? 40 : 24);
                if (namesIndex < MANY_SECTIONS || namesIndex >= sectionCount) {
                    throw error(sectionsAt, "invalid ELF shstrndx contained in sh_link", namesIndex);
                }
            }
        }
        checkSegments(segmentsAt, segmentCount, segmentBytes);
        readSections(sectionsAt, sectionCount, sectionBytes);
        if (!sections.isEmpty() && namesIndex != 0) {
            nameSections(sectionsAt, sectionBytes, (int) namesIndex);
        }
    }

    /** Reads as Go reads a stream: nothing at all is its end, a part is a truncated file. */
    private Bytes readFully(long from, long size) throws BinaryException {
        return streamed(file.window(from, size), size);
    }

    private static Bytes streamed(Bytes found, long size) throws BinaryException {
        if (size < 0 || found.length() < size) {
            throw new BinaryException(size < 0 || found.length() > 0 ? BinaryException.TRUNCATED : BinaryException.END);
        }
        return found;
    }

    /** The table of {@code count} headers. */
    private Bytes headers(long from, long count, int bytes, String many, String overflow) throws BinaryException {
        if (count < 0) {
            throw error(0, many, count);
        }
        if (count > 0 && Long.divideUnsigned(-1, count) < bytes) {
            throw error(0, overflow, count);
        }
        return count == 0 ? Bytes.of(new byte[0]) : file.read(from, count * bytes);
    }

    private void checkSegments(long at, long count, int bytes) throws BinaryException {
        Bytes headers = headers(at, count, bytes, "too many segments", "segment header overflow");
        for (int i = 0; wide && i < count; i++) {
            long offset = headers.int64(i * bytes + 8);
            if (offset < 0) {
                throw error(at + (long) i * bytes, "invalid program header offset", Long.toUnsignedString(offset));
            }
            long size = headers.int64(i * bytes + 32);
            if (size < 0) {
                throw error(at + (long) i * bytes, "invalid program header file size", Long.toUnsignedString(size));
            }
        }
    }

    private void readSections(long at, long count, int bytes) throws BinaryException {
        if (count > 0 && bytes < (wide ? 64 : 40)) {
            throw error(0, "invalid ELF shentsize", bytes);
        }
        Bytes headers = headers(at, count, bytes, "too many sections", "section header overflow");
        for (int i = 0; i < count; i++) {
            Bytes header = headers.slice(i * bytes, bytes);
            long offset = header.word(wide ? 24 : 16, wide);
            long size = header.word(wide ? 32 : 20, wide);
            if (offset < 0) {
                throw error(at + (long) i * bytes, "invalid section offset", offset);
            }
            if (size < 0) {
                throw error(at + (long) i * bytes, "invalid section size", size);
            }
            int flags = (int) header.word(8, wide);
            long compression = 0;
            long unpackedSize = size;
            if ((flags & FLAG_COMPRESSED) != 0) {
                Bytes packed = file.window(offset, size).withOrder(file.isBigEndian()).read(0, compressionHeader());
                compression = packed.uint32(0);
                unpackedSize = packed.word(wide ? 8 : 4, wide);
            }
            sections.add(new Section("", header.int32(4), flags, offset, size, header.int32(wide ? 40 : 24),
                    header.int32(wide ? 44 : 28), compression, unpackedSize));
        }
    }

    private int compressionHeader() {
        return wide ? 24 : 12;
    }

    private void nameSections(long at, int bytes, int namesIndex) throws BinaryException {
        Section names = sections.get(namesIndex);
        if (names.type != STRINGS) {
            throw error(at + (long) namesIndex * bytes, "invalid ELF section name string table type",
                    HeaderNames.SECTION_TYPE.of(Integer.toUnsignedLong(names.type)));
        }
        Bytes table = data(names);
        int lastZero = table.lastIndexOfZero();
        for (int i = 0; i < sections.size(); i++) {
            long header = at + (long) i * bytes;
            long name = file.uint32((int) header);
            String text = string(table, lastZero, name).orElse(null);
            if (text == null) {
                throw error(header, "bad section name index", name);
            }
            sections.set(i, sections.get(i).named(text));
        }
    }

    /** @param lastZero the last zero byte of the table */
    private static Optional<String> string(Bytes table, int lastZero, long at) {
        if (at > lastZero) {
            return Optional.empty();
        }
        int end = (int) at;
        while (table.uint8(end) != 0 && end - at < MAX_NAME) {
            end++;
        }
        return Optional.of(table.text((int) at, end));
    }

    // ---- sections -------------------------------------------------------------------------------------------

    /** The contents of the section, unpacked when they are compressed. */
    private Bytes data(Section section) throws BinaryException {
        if (section.type == NO_BITS) {
            return nothing(section.unpackedSize, "unexpected read from SHT_NOBITS section");
        }
        Bytes stored = file.window(section.offset, section.size);
        if (!section.isCompressed()) {
            if (section.name.startsWith(".zdebug") && stored.length() >= 12 && stored.startsWith("ZLIB")) {
                long size = stored.withOrder(true).int64(4);
                return ordered(Zlib.inflate(stored.slice(12, stored.length() - 12), size, false));
            }
            return streamed(stored, section.size);
        }
        if ((section.flags & FLAG_ALLOCATED) != 0) {
            return nothing(section.unpackedSize, error(section.offset,
                    "SHF_COMPRESSED applies only to non-allocable sections",
                    HeaderNames.COMPRESSION.of(section.compression)).getMessage());
        }
        Bytes packed = stored.slice(compressionHeader(), stored.length() - compressionHeader());
        if (section.compression != ZLIB && section.compression != ZSTD) {
            return nothing(section.unpackedSize, error(section.offset, "unknown compression type",
                    HeaderNames.COMPRESSION.of(section.compression)).getMessage());
        }
        if (section.unpackedSize == 0) {
            return stored.slice(0, 0);
        }
        return ordered(section.compression == ZLIB ? Zlib.inflate(packed, section.unpackedSize, false)
                : Zstd.decompress(packed, section.unpackedSize));
    }

    private Bytes ordered(Bytes bytes) {
        return bytes.withOrder(file.isBigEndian());
    }

    /** Reading no bytes always works; reading any fails. */
    private Bytes nothing(long size, String problem) throws BinaryException {
        if (size != 0) {
            throw new BinaryException(size < 0 ? BinaryException.TRUNCATED : problem);
        }
        return file.slice(0, 0);
    }

    // ---- symbols --------------------------------------------------------------------------------------------

    private record Symbols(Bytes entries, Bytes names, int lastZero, int entryBytes, boolean wide) {
        /** The first entry is always empty. */
        int count() {
            return entries.length() / entryBytes;
        }

        int section(int i) {
            return entries.uint16(i * entryBytes + (wide ? 6 : 14));
        }

        long value(int i) {
            return entries.word(i * entryBytes + (wide ? 8 : 4), wide);
        }

        String name(int i) {
            return string(names, lastZero, entries.uint32(i * entryBytes)).orElse("");
        }
    }

    private Symbols symbols() throws BinaryException {
        if (symbols != null) {
            return symbols;
        }
        Section table = sections.stream().filter(section -> section.type == SYMBOLS).findFirst()
                .orElseThrow(() -> new BinaryException("no symbol section"));
        Bytes entries = dataOf("cannot load symbol section: ", table);
        if (entries.length() == 0) {
            throw new BinaryException("no symbol section");
        }
        int bytes = wide ? 24 : 16;
        if (entries.length() % bytes != 0) {
            throw new BinaryException("length of symbol section is not a multiple of "
                    + (wide ? "Sym64Size" : "SymSize"));
        }
        if (table.link <= 0 || table.link >= sections.size()) {
            throw new BinaryException("cannot load string table section: section has invalid string table link");
        }
        Bytes names = dataOf("cannot load string table section: ", sections.get(table.link));
        symbols = new Symbols(entries, names, names.lastIndexOfZero(), bytes, wide);
        return symbols;
    }

    private Bytes dataOf(String problem, Section section) throws BinaryException {
        try {
            return data(section);
        } catch (BinaryException e) {
            throw new BinaryException(problem + e.getMessage());
        }
    }

    /** The values of the symbols with these names, 0 for a missing one. The last symbol of a name counts. */
    public long[] symbolValues(String... names) throws BinaryException {
        Symbols table = symbols();
        long[] values = new long[names.length];
        for (int i = 1; i < table.count(); i++) {
            int found = Arrays.asList(names).indexOf(table.name(i));
            if (found >= 0) {
                values[found] = table.value(i);
            }
        }
        return values;
    }

    /** The identifier the linker gave the build, in hex; "" when there is none. */
    public String buildId() {
        Section note = sections.stream().filter(section -> section.name.equals(".note.gnu.build-id")).findFirst()
                .orElse(null);
        if (note == null) {
            return "";
        }
        try {
            Bytes data = data(note);
            if (data.length() < 12) {
                return "";
            }
            long start = 12 + (data.uint32(0) + 3 & ~3L);
            long size = data.uint32(4);
            return start + size > data.length() ? ""
                    : HexFormat.of().formatHex(data.slice((int) start, (int) size).toByteArray());
        } catch (BinaryException e) {
            return "";
        }
    }

    // ---- debug information ----------------------------------------------------------------------------------

    public Dwarf dwarf() throws BinaryException {
        List<Dwarf.Section> debug = new ArrayList<>();
        for (int i = 0; i < sections.size(); i++) {
            int index = i;
            String name = sections.get(i).name;
            for (String prefix : List.of(".debug_", ".zdebug_")) {
                if (name.startsWith(prefix) && name.length() > prefix.length()) {
                    debug.add(new Dwarf.Section(name.substring(prefix.length()), i, () -> relocated(index)));
                }
            }
        }
        return Dwarf.read(debug);
    }

    /** The contents of a debug section. In a file that was not linked to the end its addresses are still open. */
    private Bytes relocated(int index) throws BinaryException {
        Bytes data = data(sections.get(index));
        if (type == EXECUTABLE) {
            return data;
        }
        boolean copied = false;
        for (Section section : sections) {
            if ((section.type == RELOCATIONS || section.type == RELOCATIONS_WITH_ADDEND) && section.info == index) {
                if (!copied) {
                    data = data.copy();
                    copied = true;
                }
                relocate(data, data(section));
            }
        }
        return data;
    }

    private void relocate(Bytes data, Bytes entries) throws BinaryException {
        ElfRelocation kind = ElfRelocation.of(machine, wide);
        if (entries.length() % kind.entryBytes() != 0) {
            throw new BinaryException("length of relocation section is not a multiple of " + kind.entryBytes());
        }
        Symbols table = symbols();
        for (int at = 0; at < entries.length(); at += kind.entryBytes()) {
            long offset = entries.word(at, wide);
            long info = entries.word(at + (wide ? 8 : 4), wide);
            long symbol = kind.symbol(info, file.isBigEndian());
            int size = kind.size(info, file.isBigEndian());
            if (symbol == 0 || symbol >= table.count() || size == 0) {
                continue;
            }
            int target = table.section((int) symbol);
            boolean fits = offset >= 0 && offset <= data.length() - size;
            if (!kind.hasAddend()) {
                if (fits) {
                    data.putInt32((int) offset, (int) table.value((int) symbol) + data.int32((int) offset));
                }
                continue;
            }
            long addend = wide ? entries.int64(at + 16) : entries.int32(at + 8);
            if (!fits || addend < 0 || target == 0 || target >= MANY_SECTIONS) {
                continue;
            }
            long value = table.value((int) symbol) + addend;
            if (size == Long.BYTES) {
                data.putInt64((int) offset, value);
            } else {
                data.putInt32((int) offset, (int) value);
            }
        }
    }
}
