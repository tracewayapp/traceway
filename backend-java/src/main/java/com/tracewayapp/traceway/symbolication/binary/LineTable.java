package com.tracewayapp.traceway.symbolication.binary;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/** The line table of a compilation unit: which line of which file each address comes from. */
final class LineTable {
    private static final int VERSION_WITH_FORMATS = 5;
    /** How many operands the standard opcodes have, -1 for the ones Go does not check. */
    private static final int[] KNOWN_OPERANDS = {-1, 0, 1, 1, 1, -1, 0, 0, 0, -1, 0, 0, 1};
    private static final int PATH = 1;
    private static final int DIRECTORY = 2;
    /** Directories and files take space in the table, except in one without any columns. */
    private static final int MAX_EMPTY_ENTRIES = 1 << 16;

    private final Dwarf dwarf;
    private DwarfCursor in;

    private int addressBytes;
    private int minInstructionBytes;
    private int maxOperations = 1;
    private int lineBase;
    private int lineRange;
    private int opcodeBase;
    private int[] operands;
    private final List<String> directories = new ArrayList<>();
    private final List<String> files = new ArrayList<>();
    private int headerFiles;

    private final Rows rows = new Rows();
    private long address;
    private long operation;
    private long file;
    private long line;
    private long column;

    /** The rows of the table; a row counts until the address of the next one. */
    static final class Rows {
        private final Longs addresses = new Longs();
        private final Longs lines = new Longs();
        private final Longs columns = new Longs();
        private final List<String> files = new ArrayList<>();
        private final BitSet ends = new BitSet();

        private void add(long address, String file, long line, long column, boolean end) {
            ends.set(files.size(), end);
            addresses.add(address);
            files.add(file);
            lines.add(line);
            columns.add(column);
        }

        int size() {
            return files.size();
        }

        /** Whether the row only marks where a sequence of instructions ends. */
        boolean isEnd(int row) {
            return ends.get(row);
        }

        long address(int row) {
            return addresses.get(row);
        }

        String file(int row) {
            return files.get(row);
        }

        long line(int row) {
            return lines.get(row);
        }

        long column(int row) {
            return columns.get(row);
        }
    }

    private LineTable(Dwarf dwarf, DwarfCursor in) {
        this.dwarf = dwarf;
        this.in = in;
    }

    /** @return empty when the unit has no table, or one with a header that cannot be read */
    static Optional<LineTable> of(DwarfEntry unit) throws BinaryException {
        Dwarf dwarf = unit.unit().dwarf();
        Bytes section = dwarf.lines();
        if (section == null || !unit.isNumber(DwarfAttribute.LINE_TABLE)) {
            return Optional.empty();
        }
        DwarfCursor in = new DwarfCursor(section, "line", 0);
        LineTable table = new LineTable(dwarf, in);
        try {
            in.skip(unit.value(DwarfAttribute.LINE_TABLE));
            table.readHeader(unit.unit().addressBytes(), unit.text(DwarfAttribute.DIRECTORY));
        } catch (BinaryException e) {
            return Optional.empty();
        }
        table.run();
        return Optional.of(table);
    }

    /** The file with this number, "" when the header does not have it. */
    String file(long number) {
        return number >= 0 && number < headerFiles ? files.get((int) number) : "";
    }

    Rows rows() {
        return rows;
    }

    // ---- header ---------------------------------------------------------------------------------------------

    private void readHeader(int unitAddressBytes, String directory) throws BinaryException {
        DwarfCursor.Length length = in.unitLength();
        long end = in.position() + length.bytes();
        if (end > (long) in.position() + in.remaining()) {
            throw in.error("line table end exceeds section size");
        }
        int version = in.uint16();
        if (version < 2 || version > VERSION_WITH_FORMATS) {
            throw in.error("unknown line table version " + version);
        }
        addressBytes = unitAddressBytes;
        if (version == VERSION_WITH_FORMATS) {
            addressBytes = in.uint8();
            in.uint8();
        }
        long headerLength = in.offset(length.wide()) & 0xFFFFFFFFL;
        long program = in.position() + headerLength;
        if (program > end) {
            throw in.error("malformed line table");
        }
        minInstructionBytes = in.uint8();
        if (version >= 4) {
            maxOperations = in.uint8();
        }
        in.uint8();
        lineBase = (byte) in.uint8();
        lineRange = in.uint8();
        if (maxOperations == 0 || lineRange == 0) {
            throw in.error("invalid line table header");
        }
        readOperandCounts();
        if (version == VERSION_WITH_FORMATS) {
            readTables(length.wide());
        } else {
            readOldTables(directory);
        }
        headerFiles = files.size();
        in = new DwarfCursor(dwarf.lines().slice(0, (int) end), "line", 0);
        in.moveTo((int) program);
    }

    private void readOperandCounts() throws BinaryException {
        opcodeBase = in.uint8();
        operands = new int[opcodeBase];
        for (int i = 1; i < opcodeBase; i++) {
            operands[i] = in.uint8();
        }
        for (int i = 1; i < Math.min(opcodeBase, KNOWN_OPERANDS.length); i++) {
            if (KNOWN_OPERANDS[i] >= 0 && operands[i] != KNOWN_OPERANDS[i]) {
                throw in.error("opcode " + i + " has an unexpected length");
            }
        }
    }

    private void readOldTables(String directory) throws BinaryException {
        directories.add(directory);
        for (String next = in.text(); !next.isEmpty(); next = in.text()) {
            directories.add(SourcePath.isAbsolute(next) ? next : SourcePath.join(directory, next));
        }
        // Files are counted from 1.
        files.add("");
        while (readFile()) {
            dwarf.spend(1);
        }
    }

    /** @return whether there was one */
    private boolean readFile() throws BinaryException {
        String name = in.text();
        if (name.isEmpty()) {
            return false;
        }
        long directory = in.varint();
        if (!SourcePath.isAbsolute(name)) {
            if (directory < 0 || directory >= directories.size()) {
                throw in.error("directory index too large");
            }
            name = SourcePath.join(directories.get((int) directory), name);
        }
        in.varint();
        in.varint();
        files.add(name);
        return true;
    }

    private record Column(int content, DwarfForm form) {}

    private void readTables(boolean wide) throws BinaryException {
        readTable(directories, wide);
        readTable(files, wide);
    }

    private void readTable(List<String> target, boolean wide) throws BinaryException {
        Column[] columns = new Column[in.uint8()];
        for (int i = 0; i < columns.length; i++) {
            columns[i] = new Column((int) in.varint(), DwarfForm.of((int) in.varint()));
        }
        long count = in.varint();
        if (count < 0 || count > in.remaining() + (long) MAX_EMPTY_ENTRIES) {
            throw in.error("too many entries");
        }
        // A directory can only be inside one that was read before it.
        List<String> parents = target == directories ? new ArrayList<>(Collections.nCopies((int) count, ""))
                : directories;
        for (int i = 0; i < count; i++) {
            dwarf.spend(1);
            String path = readPath(columns, parents, wide);
            if (target == directories) {
                parents.set(i, path);
            }
            target.add(path);
        }
    }

    private String readPath(Column[] columns, List<String> parents, boolean wide) throws BinaryException {
        String path = "";
        String directory = "";
        for (Column column : columns) {
            String text = "";
            long value = 0;
            switch (column.form) {
                case STRING -> text = in.text();
                case STRP -> text = text(dwarf.strings(), dwarf.string(in.offset(wide)));
                case LINE_STRP -> text = text(dwarf.lineStrings(), dwarf.lineString(in.offset(wide)));
                case STRP_SUP -> in.offset(wide);
                case STRX -> in.varint();
                case STRX1 -> in.uint8();
                case STRX2 -> in.uint16();
                case STRX3 -> in.uint24();
                case STRX4 -> in.uint32();
                case DATA1 -> value = in.uint8();
                case DATA2 -> value = in.uint16();
                case DATA4 -> value = in.uint32();
                case DATA8 -> value = in.int64();
                case DATA16 -> in.skip(16);
                case BLOCK -> in.skip(in.varint());
                case UDATA -> value = in.varint();
                case null, default -> { }
            }
            if (column.content == PATH) {
                path = text;
            } else if (column.content == DIRECTORY) {
                if (value < 0 || value >= parents.size()) {
                    throw in.error("directory index out of range");
                }
                directory = parents.get((int) value);
            }
        }
        return directory.isEmpty() || path.isEmpty() ? path : SourcePath.join(directory, path);
    }

    private static String text(Bytes section, long offset) {
        return section.text((int) offset, section.indexOfZero((int) offset));
    }

    // ---- program --------------------------------------------------------------------------------------------

    /** Collects the rows until the program ends or cannot be read any further. */
    private void run() throws BinaryException {
        reset();
        try {
            while (in.remaining() > 0) {
                step();
            }
        } catch (BinaryException e) {
            dwarf.checkSteps();
        }
    }

    private void reset() {
        address = 0;
        operation = 0;
        file = 1;
        line = 1;
        column = 0;
    }

    private void addRow(boolean end) {
        rows.add(address, file >= 0 && file < files.size() ? files.get((int) file) : "", line, column, end);
    }

    private void advance(long operations) {
        long next = operation + operations;
        address += minInstructionBytes * (next / maxOperations);
        operation = next % maxOperations;
    }

    private void step() throws BinaryException {
        dwarf.spend(1);
        int opcode = in.uint8();
        if (opcode >= opcodeBase) {
            int adjusted = opcode - opcodeBase;
            advance(adjusted / lineRange);
            line += lineBase + adjusted % lineRange;
            addRow(false);
            return;
        }
        switch (opcode) {
            case 0 -> extendedStep();
            case 1 -> addRow(false);
            case 2 -> advance(in.varint());
            case 3 -> line += in.signedVarint();
            case 4 -> file = in.varint();
            case 5 -> column = in.varint();
            case 6, 7, 10, 11 -> { }
            case 8 -> advance((255 - opcodeBase) / lineRange);
            case 9 -> address += in.uint16();
            case 12 -> in.varint();
            default -> {
                for (int i = 0; i < operands[opcode]; i++) {
                    in.varint();
                }
            }
        }
    }

    private void extendedStep() throws BinaryException {
        long length = in.varint();
        int start = in.position();
        int opcode = in.uint8();
        switch (opcode) {
            case 2 -> address = in.address(addressBytes);
            case 3 -> {
                if (!readFile()) {
                    throw in.error("malformed DW_LNE_define_file operation");
                }
            }
            case 4 -> in.varint();
            default -> { }
        }
        in.skip(start + length - in.position() & 0xFFFFFFFFL);
        if (opcode == 1) {
            addRow(true);
            reset();
        }
    }
}
