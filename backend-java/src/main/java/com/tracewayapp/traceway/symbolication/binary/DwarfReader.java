package com.tracewayapp.traceway.symbolication.binary;

/** Goes through the entries of all units, one after the other. An entry that cannot be read ends it. */
final class DwarfReader {
    private final Dwarf dwarf;
    private DwarfUnit unit;
    private DwarfCursor in;
    private boolean failed;
    private DwarfEntry last = DwarfEntry.END;

    private DwarfReader(Dwarf dwarf) {
        this.dwarf = dwarf;
    }

    static DwarfReader fromStart(Dwarf dwarf) {
        DwarfReader reader = new DwarfReader(dwarf);
        if (dwarf.units().isEmpty()) {
            reader.failed = true;
        } else {
            reader.enter(dwarf.units().getFirst());
        }
        return reader;
    }

    /** Starts at an entry of the unit, or behind one. */
    static DwarfReader at(DwarfUnit unit, int position) {
        DwarfReader reader = new DwarfReader(unit.dwarf());
        reader.unit = unit;
        reader.in = unit.cursor(position);
        return reader;
    }

    /** Starts at the entry a reference names. Offset 0 is the first entry of all. */
    static DwarfReader at(Dwarf dwarf, long offset) {
        if (offset == 0) {
            return fromStart(dwarf);
        }
        DwarfReader reader = new DwarfReader(dwarf);
        reader.seek(offset);
        return reader;
    }

    private void enter(DwarfUnit next) {
        moveTo(next, next.start());
    }

    private void moveTo(DwarfUnit next, int position) {
        unit = next;
        in = next.cursor(position);
        failed |= !next.readBases();
    }

    private void seek(long offset) {
        DwarfUnit found = dwarf.unitAt(offset);
        if (found == null) {
            failed = true;
        } else {
            moveTo(found, (int) offset);
        }
    }

    private boolean isLastUnit() {
        return unit.index() + 1 >= dwarf.units().size();
    }

    private void nextUnit() {
        enter(dwarf.units().get(unit.index() + 1));
    }

    DwarfUnit unit() {
        return unit;
    }

    int position() {
        return in.position();
    }

    /** @return the next entry, {@link DwarfEntry#END} after the last child of one, null when there is nothing left */
    DwarfEntry next() throws BinaryException {
        if (failed) {
            return null;
        }
        while (in.remaining() == 0 && !isLastUnit()) {
            nextUnit();
        }
        if (in.remaining() == 0) {
            return null;
        }
        dwarf.spend(1);
        try {
            last = DwarfEntry.read(unit, in);
            return last;
        } catch (BinaryException e) {
            failed = true;
            return null;
        }
    }

    /** Moves past the children of the entry that was just read. */
    void skipChildren() throws BinaryException {
        int depth = 0;
        while (true) {
            if (last.hasChildren() && !jumpPastChildren()) {
                depth++;
            }
            DwarfEntry entry;
            do {
                if (depth == 0) {
                    return;
                }
                entry = next();
                if (entry == null) {
                    return;
                }
                if (entry == DwarfEntry.END) {
                    depth--;
                }
            } while (entry == DwarfEntry.END || !entry.hasChildren());
        }
    }

    private boolean jumpPastChildren() {
        if (failed) {
            return true;
        }
        if (last.isReference(DwarfAttribute.SIBLING) && last.value(DwarfAttribute.SIBLING) >= in.position()) {
            seek(last.value(DwarfAttribute.SIBLING));
            return true;
        }
        if (last.isUnit() && !isLastUnit()) {
            nextUnit();
            return true;
        }
        return false;
    }
}
