package com.tracewayapp.traceway.symbolicator.binary;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** A Mach-O file, or the part of a universal one for one processor, as far as its debug information needs it. */
public final class MachOFile {
    private static final int MAGIC = 0xFEEDFACE;
    private static final int MAGIC_WIDE = 0xFEEDFACF;
    private static final int UNIVERSAL_HEADER_BYTES = 20;

    private static final int SEGMENT = 0x1;
    private static final int SYMBOL_TABLE = 0x2;
    private static final int DYNAMIC_SYMBOL_TABLE = 0xB;
    private static final int LIBRARY = 0xC;
    private static final int SEGMENT_WIDE = 0x19;
    private static final int UUID = 0x1B;
    private static final int LIBRARY_PATH = 0x8000001C;

    /** Section names are cut off after 16 characters. */
    private static final int MAX_NAME = 16;
    private static final List<String> LONG_NAMES = List.of("__debug_str_offsets", "__zdebug_line_str",
            "__zdebug_loclists", "__zdebug_pubnames", "__zdebug_pubtypes", "__zdebug_rnglists",
            "__zdebug_str_offsets");

    private final Bytes file;
    private final boolean wide;
    private final int processor;
    private final int subprocessor;
    private final int type;
    private final List<Section> sections = new ArrayList<>();
    private long symbolCount = -1;
    private long checkedSymbols;
    private Long textAddress;
    private String uuid = "";

    private record Section(String name, long offset, long size) {}

    private MachOFile(Bytes file, boolean wide) throws BinaryException {
        this.file = file;
        this.wide = wide;
        if (file.length() < 28) {
            throw new BinaryException(BinaryException.TRUNCATED);
        }
        processor = file.int32(4);
        subprocessor = file.int32(8);
        type = file.int32(12);
        readCommands(wide ? 32 : 28, file.uint32(16), file.uint32(20));
    }

    /** The parts of a file: one for each processor of a universal file. */
    public static List<MachOFile> read(byte[] data) throws BinaryException {
        if (data.length < 4) {
            throw new BinaryException("not a Mach-O file: too short");
        }
        Bytes file = Bytes.of(data);
        int magic = file.int32(0);
        if (magic == 0xBEBAFECA || magic == 0xCAFEBABE) {
            try {
                return readUniversal(file.withOrder(true));
            } catch (BinaryException e) {
                throw new BinaryException("reading fat Mach-O: " + e.getMessage());
            }
        }
        try {
            return List.of(readOne(file));
        } catch (BinaryException e) {
            throw new BinaryException("not a Mach-O file: " + e.getMessage());
        }
    }

    private static BinaryException error(long at, String message) {
        return new BinaryException(message + " in record at byte 0x" + Long.toHexString(at));
    }

    private static MachOFile readOne(Bytes file) throws BinaryException {
        if (file.length() < 4) {
            throw new BinaryException(BinaryException.END);
        }
        for (boolean big : new boolean[] {true, false}) {
            int magic = file.withOrder(big).int32(0);
            if (magic == MAGIC || magic == MAGIC_WIDE) {
                return new MachOFile(file.withOrder(big), magic == MAGIC_WIDE);
            }
        }
        throw error(0, "invalid magic number");
    }

    private static List<MachOFile> readUniversal(Bytes file) throws BinaryException {
        if (file.uint8(0) != 0xCA) {
            throw error(0, "invalid magic number");
        }
        if (file.length() < 8) {
            throw error(4, "invalid fat_header");
        }
        long count = file.uint32(4);
        if (count < 1) {
            throw error(8, "file contains no images");
        }
        List<MachOFile> parts = new ArrayList<>();
        Set<Long> processors = new HashSet<>();
        for (long i = 0; i < count; i++) {
            long at = 8 + i * UNIVERSAL_HEADER_BYTES;
            Bytes header = file.window(at, UNIVERSAL_HEADER_BYTES);
            if (header.length() < UNIVERSAL_HEADER_BYTES) {
                throw error(at, "invalid fat_arch header");
            }
            MachOFile part = readOne(file.window(header.uint32(8), header.uint32(12)));
            at += UNIVERSAL_HEADER_BYTES;
            int processor = header.int32(0);
            int subprocessor = header.int32(4);
            if (!processors.add((long) processor << 32 | Integer.toUnsignedLong(subprocessor))) {
                throw error(at, "duplicate architecture cpu="
                        + HeaderNames.PROCESSOR.of(Integer.toUnsignedLong(processor)) + ", subcpu=0x"
                        + Integer.toHexString(subprocessor));
            }
            if (!parts.isEmpty() && part.type != parts.getFirst().type) {
                throw error(at, "Mach-O type for architecture #" + i + " (type="
                        + HeaderNames.FILE_TYPE.hex(Integer.toUnsignedLong(part.type))
                        + ") does not match first (type=" + HeaderNames.FILE_TYPE.hex(
                        Integer.toUnsignedLong(parts.getFirst().type)) + ")");
            }
            parts.add(part);
        }
        return parts;
    }

    // ---- load commands --------------------------------------------------------------------------------------

    private void readCommands(int start, long count, long bytes) throws BinaryException {
        Bytes commands = file.read(start, bytes);
        int at = 0;
        for (long i = 0; i < count; i++) {
            if (commands.length() - at < 8) {
                throw error(start + at, "command block too small");
            }
            long size = commands.uint32(at + 4);
            if (size < 8 || size > commands.length() - at) {
                throw error(start + at, "invalid command block size");
            }
            Bytes command = commands.slice(at, (int) size);
            at += (int) size;
            readCommand(command, start + at);
        }
    }

    /** @param end where the command ends, which is what errors name */
    private void readCommand(Bytes command, int end) throws BinaryException {
        switch (command.int32(0)) {
            case LIBRARY_PATH -> checkText(command, 12, end, "invalid path in rpath command");
            case LIBRARY -> checkText(command, 24, end, "invalid name in dynamic library command");
            case SYMBOL_TABLE -> readSymbols(command, end);
            case DYNAMIC_SYMBOL_TABLE -> checkDynamicSymbols(command, end);
            case SEGMENT, SEGMENT_WIDE -> readSegment(command, end);
            case UUID -> {
                if (uuid.isEmpty() && command.length() >= 24) {
                    uuid = HexFormat.of().formatHex(command.slice(8, 16).toByteArray());
                }
            }
            default -> { }
        }
    }

    private static void need(Bytes command, int bytes) throws BinaryException {
        if (command.length() < bytes) {
            throw new BinaryException(BinaryException.TRUNCATED);
        }
    }

    private static void checkText(Bytes command, int bytes, int end, String problem) throws BinaryException {
        need(command, bytes);
        if (command.uint32(8) >= command.length()) {
            throw error(end, problem + " '" + command.uint32(8) + "'");
        }
    }

    /** The symbols are not used, but a file whose table is broken is refused. */
    private void readSymbols(Bytes command, int end) throws BinaryException {
        need(command, 24);
        long namesBytes = command.uint32(20);
        file.read(command.uint32(16), namesBytes);
        long count = command.uint32(12);
        int symbolBytes = wide ? 16 : 12;
        Bytes symbols = file.read(command.uint32(8), count * symbolBytes);
        checkedSymbols += count;
        if (checkedSymbols > file.length()) {
            throw error(end, "too many symbols");
        }
        for (int i = 0; i < count; i++) {
            long name = symbols.uint32(i * symbolBytes);
            if (name >= namesBytes) {
                throw error(end, "invalid name in symbol table '" + name + "'");
            }
        }
        symbolCount = count;
    }

    private void checkDynamicSymbols(Bytes command, int end) throws BinaryException {
        need(command, 80);
        if (symbolCount < 0) {
            throw error(end, "dynamic symbol table seen before any ordinary symbol table");
        }
        long first = command.uint32(24);
        long last = first + command.uint32(28) & 0xFFFFFFFFL;
        if (first > symbolCount) {
            throw error(end, "undefined symbols index in dynamic symbol table command is greater than symbol table"
                    + " length (" + first + " > " + symbolCount + ")");
        }
        if (last > symbolCount) {
            throw error(end, "number of undefined symbols after index in dynamic symbol table command is greater than"
                    + " symbol table length (" + last + " > " + symbolCount + ")");
        }
        file.read(command.uint32(56), command.uint32(60) * 4);
    }

    private void readSegment(Bytes command, int end) throws BinaryException {
        boolean large = command.int32(0) == SEGMENT_WIDE;
        int header = large ? 72 : 56;
        need(command, header);
        if (textAddress == null && name(command, 8).equals("__TEXT")) {
            textAddress = command.word(24, large);
        }
        long count = command.uint32(large ? 64 : 48);
        int bytes = large ? 80 : 68;
        for (long i = 0; i < count; i++) {
            Bytes section = command.window(header + i * bytes, bytes).withOrder(command.isBigEndian());
            if (section.length() < bytes) {
                throw new BinaryException(section.length() == 0 ? BinaryException.END : BinaryException.TRUNCATED);
            }
            int numbers = large ? 48 : 40;
            sections.add(new Section(name(section, 0), section.uint32(numbers), section.word(large ? 40 : 36, large)));
            long relocations = section.uint32(numbers + 12);
            file.read(section.uint32(numbers + 8), relocations * 8);
        }
        long offset = command.word(large ? 40 : 32, large);
        long size = command.word(large ? 48 : 36, large);
        if (offset < 0) {
            throw error(end, "invalid section offset '" + Long.toUnsignedString(offset) + "'");
        }
        if (size < 0) {
            throw error(end, "invalid section file size '" + Long.toUnsignedString(size) + "'");
        }
    }

    private static String name(Bytes data, int at) {
        int zero = data.indexOfZero(at);
        return data.text(at, zero < 0 ? at + MAX_NAME : Math.min(zero, at + MAX_NAME));
    }

    // ---- contents -------------------------------------------------------------------------------------------

    /** The identifier of the build in lowercase hex, "" when it has none. */
    public String uuid() {
        return uuid;
    }

    /** The processor under the name symbol files are stored with. */
    public String architecture() {
        return switch (processor) {
            case 0x0100000C -> "arm64";
            case 0x01000007 -> "x64";
            case 12 -> "arm";
            case 7 -> "ia32";
            default -> "cpu_" + Integer.toUnsignedString(processor);
        };
    }

    /** Where the code was linked to, 0 when that is not known. */
    public long textAddress() {
        return textAddress == null ? 0 : textAddress;
    }

    public Dwarf dwarf() throws BinaryException {
        List<Dwarf.Section> debug = new ArrayList<>();
        for (int i = 0; i < sections.size(); i++) {
            Section section = sections.get(i);
            String name = fullName(section.name);
            for (String prefix : List.of("__debug_", "__zdebug_")) {
                if (name.startsWith(prefix) && name.length() > prefix.length()) {
                    debug.add(new Dwarf.Section(name.substring(prefix.length()), i, () -> data(section)));
                }
            }
        }
        return Dwarf.read(debug);
    }

    private static String fullName(String name) {
        return LONG_NAMES.stream().filter(full -> full.substring(0, MAX_NAME).equals(name)).findFirst().orElse(name);
    }

    private Bytes data(Section section) throws BinaryException {
        Bytes data = file.read(section.offset, section.size);
        if (data.length() >= 12 && data.startsWith("ZLIB")) {
            return Zlib.inflate(data.slice(12, data.length() - 12), data.withOrder(true).int64(4), true);
        }
        return data;
    }
}
