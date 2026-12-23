package com.tracewayapp.traceway.symbolication.binary;

import java.util.ArrayList;
import java.util.List;

/** A function, or a function or block inside one, whose own scopes are read when they are first needed. */
final class SymbolScope {
    private final DwarfEntry entry;
    private final DwarfUnit bodyUnit;
    private final int body;
    private List<SymbolScope> children;
    private ScopeIndex index;
    private String name;

    /** @param reader the reader that has just read the entry */
    SymbolScope(DwarfEntry entry, DwarfReader reader) {
        this.entry = entry;
        bodyUnit = reader.unit();
        body = reader.position();
    }

    DwarfEntry entry() {
        return entry;
    }

    String name() throws BinaryException {
        if (name == null) {
            name = entry.unit().dwarf().name(entry);
        }
        return name;
    }

    /** @return the scope directly inside this one that covers the address, null when there is none */
    SymbolScope at(long address) throws BinaryException {
        if (children == null) {
            readChildren();
        }
        int found = index.at(address);
        return found < 0 ? null : children.get(found);
    }

    private void readChildren() throws BinaryException {
        children = new ArrayList<>();
        List<Longs> ranges = new ArrayList<>();
        if (entry.hasChildren()) {
            DwarfReader reader = DwarfReader.at(bodyUnit, body);
            for (DwarfEntry child = reader.next(); child != null && child != DwarfEntry.END; child = reader.next()) {
                if (child.isFunction() || child.tag() == DwarfEntry.LEXICAL_BLOCK) {
                    Longs covered = bodyUnit.dwarf().ranges(child);
                    if (covered != null) {
                        children.add(new SymbolScope(child, reader));
                        ranges.add(covered);
                    }
                }
                reader.skipChildren();
            }
        }
        index = ScopeIndex.of(ranges);
    }
}
