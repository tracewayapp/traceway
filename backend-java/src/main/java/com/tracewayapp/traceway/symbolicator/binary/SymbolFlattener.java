package com.tracewayapp.traceway.symbolicator.binary;

import com.tracewayapp.traceway.symbolicator.Frame;
import com.tracewayapp.traceway.symbolicator.flat.AddressArtifact;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/** Turns debug information into the functions at every address, which is all that symbolication asks for. */
public final class SymbolFlattener {
    private static final int MAX_INLINED = 64;

    private final Dwarf dwarf;
    private final UnaryOperator<String> shortenPath;
    private final Map<String, String> paths = new HashMap<>();
    private final AddressArtifact.Builder artifact = new AddressArtifact.Builder();

    private SymbolFlattener(Dwarf dwarf, UnaryOperator<String> shortenPath) {
        this.dwarf = dwarf;
        this.shortenPath = shortenPath;
    }

    /** @param shortenPath what to show of the path of a source file */
    public static AddressArtifact.Builder flatten(Dwarf dwarf, UnaryOperator<String> shortenPath)
            throws BinaryException {
        SymbolFlattener flattener = new SymbolFlattener(dwarf, shortenPath);
        DwarfReader reader = DwarfReader.fromStart(dwarf);
        for (DwarfEntry unit = reader.next(); unit != null; unit = reader.next()) {
            if (unit.tag() != DwarfEntry.COMPILE_UNIT) {
                reader.skipChildren();
            } else if (unit.hasChildren()) {
                flattener.addUnit(unit, reader);
            }
        }
        return flattener.artifact;
    }

    private record Function(long start, long end, SymbolScope scope) {}

    /** A line of code and the addresses that come from it. */
    private record Row(long start, long end, String file, long line, long column) {
        static final Row UNKNOWN = new Row(0, 0, "", 0, 0);
    }

    private record Spot(String function, String file, long line, long column) {}

    private void addUnit(DwarfEntry unit, DwarfReader reader) throws BinaryException {
        List<Function> functions = new ArrayList<>();
        Longs bounds = new Longs();
        readFunctions(reader, functions, bounds);
        LineTable lines = functions.isEmpty() ? null : LineTable.of(unit).orElse(null);
        if (lines == null) {
            return;
        }
        List<Row> rows = rows(lines.rows(), bounds);
        functions.sort(Comparator.comparingLong(function -> function.start ^ Long.MIN_VALUE));
        rows.sort(Comparator.comparingLong(row -> row.start ^ Long.MIN_VALUE));
        addRanges(bounds.sortedUnique(), functions, rows, lines);
    }

    /** Collects the functions of a unit and every address where a function starts or ends, inlined ones too. */
    private void readFunctions(DwarfReader reader, List<Function> functions, Longs bounds) throws BinaryException {
        int depth = 0;
        for (DwarfEntry entry = reader.next(); entry != null; entry = reader.next()) {
            if (entry == DwarfEntry.END) {
                if (--depth < 0) {
                    return;
                }
                continue;
            }
            Longs ranges = entry.isFunction() ? dwarf.ranges(entry) : null;
            SymbolScope scope = null;
            for (int i = 0; ranges != null && i < ranges.size(); i += 2) {
                long start = ranges.get(i);
                long end = ranges.get(i + 1);
                if (Long.compareUnsigned(start, end) < 0) {
                    bounds.add(start);
                    bounds.add(end);
                    if (entry.tag() == DwarfEntry.SUBPROGRAM && depth == 0) {
                        scope = scope == null ? new SymbolScope(entry, reader) : scope;
                        functions.add(new Function(start, end, scope));
                    }
                }
            }
            if (entry.hasChildren()) {
                depth++;
            }
        }
    }

    private static List<Row> rows(LineTable.Rows table, Longs bounds) {
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i + 1 < table.size(); i++) {
            long start = table.address(i);
            long end = table.address(i + 1);
            if (!table.isEnd(i) && Long.compareUnsigned(start, end) < 0) {
                rows.add(new Row(start, end, table.file(i), table.line(i), table.column(i)));
                bounds.add(start);
                bounds.add(end);
            }
        }
        return rows;
    }

    private void addRanges(Longs bounds, List<Function> functions, List<Row> rows, LineTable lines)
            throws BinaryException {
        List<Spot> previous = List.of();
        int function = -1;
        int row = -1;
        for (int i = 0; i + 1 < bounds.size(); i++) {
            long start = bounds.get(i);
            while (function + 1 < functions.size()
                    && Long.compareUnsigned(functions.get(function + 1).start, start) <= 0) {
                function++;
            }
            while (row + 1 < rows.size() && Long.compareUnsigned(rows.get(row + 1).start, start) <= 0) {
                row++;
            }
            if (function < 0 || Long.compareUnsigned(start, functions.get(function).end) >= 0) {
                previous = List.of();
                continue;
            }
            Row line = row < 0 || Long.compareUnsigned(start, rows.get(row).end) >= 0 ? Row.UNKNOWN : rows.get(row);
            List<Spot> spots = spots(functions.get(function).scope, start, line, lines);
            long end = bounds.get(i + 1);
            if (spots.equals(previous) && artifact.endsAt(start)) {
                artifact.extend(end);
            } else {
                artifact.add(start, end, frames(spots));
            }
            previous = spots;
        }
    }

    /** The function at the address and the ones inlined into it there, innermost first. */
    private List<Spot> spots(SymbolScope function, long address, Row line, LineTable lines) throws BinaryException {
        List<SymbolScope> chain = new ArrayList<>();
        for (SymbolScope scope = function; scope != null; scope = scope.at(address)) {
            dwarf.spend(1);
            if (scope.entry().isFunction()) {
                chain.add(scope);
            }
        }
        List<Spot> spots = new ArrayList<>();
        Spot at = new Spot("", line.file, line.line, line.column);
        for (int i = chain.size() - 1; i >= Math.max(0, chain.size() - MAX_INLINED); i--) {
            spots.add(new Spot(chain.get(i).name(), at.file, at.line, at.column));
            DwarfEntry inlined = chain.get(i).entry();
            String file = inlined.isNumber(DwarfAttribute.CALL_FILE)
                    ? lines.file(inlined.value(DwarfAttribute.CALL_FILE)) : "";
            at = new Spot("", file, inlined.numberOrZero(DwarfAttribute.CALL_LINE),
                    inlined.numberOrZero(DwarfAttribute.CALL_COLUMN));
        }
        return spots;
    }

    private List<Frame> frames(List<Spot> spots) {
        return spots.stream().map(spot -> new Frame(spot.function, paths.computeIfAbsent(spot.file, shortenPath),
                (int) spot.line, (int) spot.column)).toList();
    }
}
