package com.tracewayapp.traceway.symbolicator.binary;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The debug information of a file: DWARF versions 2 to 5. */
public final class Dwarf {
    /** The sections that are read before anything is parsed, as far as the file has them. */
    private static final Set<String> FIRST = Set.of("abbrev", "info", "str", "line", "ranges");
    /**
     * How many entries are read for one name. A damaged file can have them refer to each other in a circle, and servers that
     * stop elsewhere would write another index.
     */
    private static final int MAX_NAME_HOPS = 64;
    private static final long MAX_LOADED_BYTES = 4L << 30;
    /** More work than any real file needs. A small file can refer to the same data over and over. */
    private static final long MAX_STEPS = 1L << 31;

    private static final int SKELETON = 4;
    private static final int SPLIT_COMPILE = 5;
    private static final int TYPE = 2;
    private static final int SPLIT_TYPE = 6;

    private final Map<String, Bytes> sections;
    private final int lastString;
    private final Map<Long, DwarfAbbreviations> abbreviations = new HashMap<>();
    private long abbreviationBytes;
    private final List<DwarfUnit> units = new ArrayList<>();
    private int lastLineString = -1;
    private long steps;
    private long ranges;

    interface Source {
        Bytes load() throws BinaryException;
    }

    /** @param index the number of the section in the file, which errors about type units name */
    record Section(String name, int index, Source source) {}

    private Dwarf(Map<String, Bytes> sections) throws BinaryException {
        this.sections = sections;
        Bytes info = info();
        int length = info == null ? 0 : info.length();
        boolean wide = length >= 6 && info.uint8(0) == 0xFF && info.uint8(1) == 0xFF && info.uint8(2) == 0xFF
                && info.uint8(3) == 0xFF;
        if (length < (wide ? 14 : 6)) {
            throw DwarfCursor.error("info", length, "too short");
        }
        int version = wide ? 12 : 4;
        boolean firstZero = info.uint8(version) == 0;
        boolean secondZero = info.uint8(version + 1) == 0;
        if (firstZero == secondZero) {
            throw DwarfCursor.error("info", 4, firstZero ? "unsupported version 0" : "cannot determine byte order");
        }
        // The information has its own byte order, whatever the file says.
        sections.replaceAll((name, data) -> data.withOrder(firstZero));
        lastString = lastZero(strings());
        readUnits();
    }

    static Dwarf read(List<Section> list) throws BinaryException {
        Map<String, Bytes> sections = new HashMap<>();
        long loaded = 0;
        for (Section section : list) {
            if (FIRST.contains(section.name)) {
                Bytes data = section.source.load();
                loaded = checkLoaded(loaded + data.length());
                sections.put(section.name, data);
            }
        }
        Dwarf dwarf = new Dwarf(sections);
        for (Section section : list) {
            if (FIRST.contains(section.name)) {
                continue;
            }
            Bytes data = section.source.load().withOrder(dwarf.info().isBigEndian());
            loaded = checkLoaded(loaded + data.length());
            if (section.name.equals("types")) {
                dwarf.checkTypes("types-" + section.index, data);
            } else {
                sections.put(section.name, data);
            }
        }
        dwarf.lastLineString = lastZero(dwarf.lineStrings());
        return dwarf;
    }

    private static long checkLoaded(long bytes) throws BinaryException {
        if (bytes > MAX_LOADED_BYTES) {
            throw new BinaryException("debug information is too large");
        }
        return bytes;
    }

    private static int lastZero(Bytes section) {
        return section == null ? -1 : section.lastIndexOfZero();
    }

    // ---- sections, null when the file does not have them -----------------------------------------------------

    Bytes info() {
        return sections.get("info");
    }

    Bytes strings() {
        return sections.get("str");
    }

    Bytes lineStrings() {
        return sections.get("line_str");
    }

    Bytes lines() {
        return sections.get("line");
    }

    Bytes addresses() {
        return sections.get("addr");
    }

    Bytes stringOffsets() {
        return sections.get("str_offsets");
    }

    Bytes rangeLists() {
        return sections.get("rnglists");
    }

    /** Checks that a text starts here, which needs its end. */
    long string(long offset) throws BinaryException {
        return text("str", offset, lastString);
    }

    long lineString(long offset) throws BinaryException {
        return text("line_str", offset, lastLineString);
    }

    private static long text(String section, long offset, int last) throws BinaryException {
        if (offset < 0 || offset > last) {
            throw DwarfCursor.error(section, 0, "underflow");
        }
        return offset;
    }

    void spend(long count) throws BinaryException {
        steps += count;
        checkSteps();
    }

    /** To be called where unreadable data is tolerated, so that running out of steps is not. */
    void checkSteps() throws BinaryException {
        if (steps > MAX_STEPS) {
            throw new BinaryException("debug information takes too long to read");
        }
    }

    // ---- units ----------------------------------------------------------------------------------------------

    List<DwarfUnit> units() {
        return units;
    }

    /** @return the unit with this entry, null when there is none */
    DwarfUnit unitAt(long offset) {
        int low = 0;
        int high = units.size();
        while (low < high) {
            int middle = low + high >>> 1;
            if (units.get(middle).start() > offset) {
                high = middle;
            } else {
                low = middle + 1;
            }
        }
        DwarfUnit unit = low == 0 ? null : units.get(low - 1);
        return unit != null && offset < unit.end() ? unit : null;
    }

    private void readUnits() throws BinaryException {
        DwarfCursor in = new DwarfCursor(info(), "info", 0);
        int last = 0;
        while (in.remaining() > 0) {
            long length = in.unitLength().bytes();
            in.skip(length);
            if (length > 0) {
                last = in.position();
            }
        }
        in.moveTo(0);
        while (in.position() < last) {
            units.add(readUnit(in));
        }
    }

    private DwarfUnit readUnit(DwarfCursor in) throws BinaryException {
        int base = in.position();
        DwarfCursor.Length length;
        do {
            length = in.unitLength();
        } while (length.bytes() == 0);
        int content = in.position();
        int version = in.uint16();
        if (version < 2 || version > 5) {
            throw in.error("unsupported DWARF version " + version);
        }
        int type = 0;
        int addressBytes = 0;
        if (version == 5) {
            type = in.uint8();
            addressBytes = in.uint8();
        }
        DwarfAbbreviations table = abbreviations(in.offset(length.wide()));
        if (version < 5) {
            addressBytes = in.uint8();
        }
        if (type == SKELETON || type == SPLIT_COMPILE) {
            in.skip(8);
        } else if (type == TYPE || type == SPLIT_TYPE) {
            in.skip(8);
            in.offset(length.wide());
        }
        int start = in.position();
        in.skip(rest(length, content, in));
        return new DwarfUnit(this, units.size(), base, start, in.position(),
                new DwarfUnit.Header(version, length.wide(), addressBytes, table));
    }

    /** What is left of a unit after its header; far too much when the header is longer than the unit says it is. */
    private static long rest(DwarfCursor.Length length, int content, DwarfCursor in) {
        return length.bytes() - (in.position() - content) & 0xFFFFFFFFL;
    }

    private DwarfAbbreviations abbreviations(long offset) throws BinaryException {
        DwarfAbbreviations known = abbreviations.get(offset);
        if (known != null) {
            return known;
        }
        Bytes section = sections.get("abbrev");
        int length = section == null ? 0 : section.length();
        Bytes data = section == null || offset < 0 || offset > length ? Bytes.of(new byte[0])
                : section.slice((int) offset, length - (int) offset);
        DwarfCursor in = new DwarfCursor(data, "abbrev", 0);
        DwarfAbbreviations table = DwarfAbbreviations.read(in);
        abbreviationBytes += in.position();
        if (abbreviationBytes > 8L * length + 65536) {
            throw in.error("tables overlap");
        }
        abbreviations.put(offset, table);
        return table;
    }

    /** Units with only types are not used, but a file with broken ones is refused. */
    private void checkTypes(String name, Bytes data) throws BinaryException {
        DwarfCursor in = new DwarfCursor(data, name, 0);
        while (in.remaining() > 0) {
            DwarfCursor.Length length = in.unitLength();
            int content = in.position();
            int version = in.uint16();
            if (version != 4) {
                throw in.error("unsupported DWARF version " + version);
            }
            if (in.remaining() < (length.wide() ? 8 : 4)) {
                abbreviations(0);
            }
            abbreviations(in.offset(length.wide()));
            in.uint8();
            in.int64();
            if (in.offset(length.wide()) >>> 32 != 0) {
                throw in.error("type unit type offset overflow");
            }
            in.skip(rest(length, content, in));
        }
    }

    // ---- functions ------------------------------------------------------------------------------------------

    /** The name of a function, which an inlined copy or a definition takes from elsewhere. */
    String name(DwarfEntry entry) throws BinaryException {
        DwarfEntry named = entry;
        for (int read = 0; named != null && read < MAX_NAME_HOPS; read++) {
            String own = named.text(DwarfAttribute.NAME);
            if (!own.isEmpty()) {
                return own;
            }
            named = origin(named);
        }
        return "<unknown>";
    }

    /** The entry another one takes its name from, null when there is none that can be read. */
    private DwarfEntry origin(DwarfEntry entry) throws BinaryException {
        for (DwarfAttribute reference : List.of(DwarfAttribute.ABSTRACT_ORIGIN, DwarfAttribute.SPECIFICATION)) {
            DwarfEntry origin = entry.isReference(reference) ? DwarfReader.at(this, entry.value(reference)).next() : null;
            if (origin != null) {
                return origin;
            }
        }
        return null;
    }

    // ---- address ranges -------------------------------------------------------------------------------------

    /** The addresses of an entry as pairs of start and end, null when they cannot be read. */
    Longs ranges(DwarfEntry entry) throws BinaryException {
        Longs result = new Longs();
        if (entry.isUnsigned(DwarfAttribute.LOW_PC)) {
            long low = entry.value(DwarfAttribute.LOW_PC);
            DwarfForm high = entry.form(DwarfAttribute.HIGH_PC);
            if (high != null && high.isAddress()) {
                addRange(result, low, entry.value(DwarfAttribute.HIGH_PC));
            } else if (high != null && high.isConstant() && high != DwarfForm.DATA16) {
                addRange(result, low, low + entry.value(DwarfAttribute.HIGH_PC));
            }
        }
        DwarfForm form = entry.form(DwarfAttribute.RANGES);
        if (form == null) {
            return result;
        }
        try {
            if (entry.unit().version() >= 5 && rangeLists() != null) {
                if (form == DwarfForm.SEC_OFFSET || form == DwarfForm.RNGLISTX) {
                    readRangeList(entry, result);
                }
            } else if (entry.isNumber(DwarfAttribute.RANGES) && sections.containsKey("ranges")) {
                readRanges(entry, result);
            }
            return result;
        } catch (BinaryException e) {
            checkRanges();
            return null;
        }
    }

    private void addRange(Longs result, long start, long end) throws BinaryException {
        result.add(start);
        result.add(end);
        ranges++;
        checkRanges();
    }

    /** Entries can share a list of ranges, but not so often that the lists fill the memory. */
    private void checkRanges() throws BinaryException {
        spend(1);
        if (ranges > Math.max(1L << 24, info().length() / 4)) {
            throw new BinaryException("debug information has too many address ranges");
        }
    }

    /** The entry the ranges of another are relative to. */
    private static DwarfEntry baseOf(DwarfEntry entry) throws BinaryException {
        return entry.tag() == DwarfEntry.COMPILE_UNIT ? entry : entry.unit().first();
    }

    private static long baseAddress(DwarfEntry base) {
        return base.isUnsigned(DwarfAttribute.ENTRY_PC) ? base.value(DwarfAttribute.ENTRY_PC)
                : base.isUnsigned(DwarfAttribute.LOW_PC) ? base.value(DwarfAttribute.LOW_PC) : 0;
    }

    /** Reads the ranges of versions 2 to 4: pairs until two zeros; the highest address announces a new base. */
    private void readRanges(DwarfEntry entry, Longs result) throws BinaryException {
        Bytes section = sections.get("ranges");
        long base = baseAddress(baseOf(entry));
        DwarfCursor in = new DwarfCursor(section, "ranges", 0);
        in.skip(entry.value(DwarfAttribute.RANGES));
        int size = entry.unit().addressBytes();
        if (size != 1 && size != 2 && size != 4 && size != 8) {
            return;
        }
        long highest = -1L >>> 64 - size * 8;
        while (in.remaining() >= size) {
            long low = in.address(size);
            long high = in.remaining() < size ? 0 : in.address(size);
            if (low == 0 && high == 0) {
                return;
            }
            if (low == highest) {
                base = high;
            } else {
                addRange(result, base + low, base + high);
            }
        }
    }

    private void readRangeList(DwarfEntry entry, Longs result) throws BinaryException {
        DwarfEntry unit = baseOf(entry);
        long base = baseAddress(unit);
        long table = unit.numberOrZero(DwarfAttribute.ADDRESS_BASE);
        DwarfUnit format = entry.unit();
        int size = format.addressBytes();
        DwarfCursor in = new DwarfCursor(rangeLists(), "rnglists", 0);
        in.skip(entry.value(DwarfAttribute.RANGES));
        while (true) {
            spend(1);
            switch (in.uint8()) {
                case 0 -> {
                    return;
                }
                case 1 -> base = format.address(table, in.varint());
                case 2 -> addRange(result, format.address(table, in.varint()), format.address(table, in.varint()));
                case 3 -> {
                    long start = format.address(table, in.varint());
                    addRange(result, start, start + in.varint());
                }
                case 4 -> addRange(result, base + in.varint(), base + in.varint());
                case 5 -> base = in.address(size);
                case 6 -> addRange(result, in.address(size), in.address(size));
                case 7 -> {
                    long start = in.address(size);
                    addRange(result, start, start + in.varint());
                }
                default -> { }
            }
        }
    }
}
