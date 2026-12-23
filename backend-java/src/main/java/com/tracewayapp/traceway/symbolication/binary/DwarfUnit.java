package com.tracewayapp.traceway.symbolication.binary;

/** A compilation unit: the entries of one source file, with the offsets they are relative to. */
final class DwarfUnit {
    private final Dwarf dwarf;
    private final int index;
    private final int base;
    private final int start;
    private final int end;
    private final Header header;

    private boolean basesRead;
    private long stringOffsetsBase;
    private long addressBase;
    private long rangeListsBase;
    private DwarfEntry first;

    /** @param wide whether offsets into other sections take 8 bytes */
    record Header(int version, boolean wide, int addressBytes, DwarfAbbreviations abbreviations) {}

    /**
     * @param base where the unit starts, which its references are relative to
     * @param start where its entries start
     */
    DwarfUnit(Dwarf dwarf, int index, int base, int start, int end, Header header) {
        this.dwarf = dwarf;
        this.index = index;
        this.base = base;
        this.start = start;
        this.end = end;
        this.header = header;
    }

    Dwarf dwarf() {
        return dwarf;
    }

    int index() {
        return index;
    }

    int start() {
        return start;
    }

    int end() {
        return end;
    }

    int version() {
        return header.version;
    }

    boolean isWide() {
        return header.wide;
    }

    int addressBytes() {
        return header.addressBytes;
    }

    DwarfAbbreviations abbreviations() {
        return header.abbreviations;
    }

    DwarfCursor cursor(int position) {
        DwarfCursor cursor = new DwarfCursor(dwarf.info().slice(0, end), "info", 0);
        cursor.moveTo(position);
        return cursor;
    }

    /**
     * Since version 5 the first entry says where this unit's part of the other sections starts.
     *
     * @return false when that entry cannot be read, once
     */
    boolean readBases() {
        if (version() < 5 || basesRead) {
            return true;
        }
        basesRead = true;
        try {
            DwarfEntry entry = DwarfEntry.read(this, cursor(start));
            stringOffsetsBase = entry.numberOrZero(DwarfAttribute.STRING_OFFSETS_BASE);
            addressBase = entry.numberOrZero(DwarfAttribute.ADDRESS_BASE);
            rangeListsBase = entry.numberOrZero(DwarfAttribute.RANGE_LISTS_BASE);
            return true;
        } catch (BinaryException e) {
            return false;
        }
    }

    DwarfEntry first() throws BinaryException {
        if (first == null) {
            first = DwarfEntry.read(this, cursor(start));
        }
        return first;
    }

    long reference(long offset) {
        return offset + base & 0xFFFFFFFFL;
    }

    long address(long number) throws BinaryException {
        return address(addressBase, number);
    }

    /** Looks an address up in the address table. */
    long address(long tableBase, long number) throws BinaryException {
        if (dwarf.addresses() == null) {
            throw DwarfCursor.error("addr", 0, "underflow");
        }
        DwarfCursor table = new DwarfCursor(dwarf.addresses(), "addr", 0);
        table.skip(number * addressBytes() + tableBase);
        return table.address(addressBytes());
    }

    /** Looks a text up in the string offset table. @return where it is among the strings */
    long string(long number) throws BinaryException {
        return dwarf.string(offset(dwarf.stringOffsets(), "str_offsets", stringOffsetsBase, number));
    }

    /** Looks a range list up in the table of range lists. */
    long rangeList(long number) throws BinaryException {
        return rangeListsBase + offset(dwarf.rangeLists(), "rnglists", rangeListsBase, number);
    }

    private long offset(Bytes section, String name, long tableBase, long number) throws BinaryException {
        if (section == null) {
            throw DwarfCursor.error(name, 0, "underflow");
        }
        DwarfCursor table = new DwarfCursor(section, name, 0);
        table.skip(number * (isWide() ? 8 : 4) + tableBase);
        return table.offset(isWide());
    }
}
