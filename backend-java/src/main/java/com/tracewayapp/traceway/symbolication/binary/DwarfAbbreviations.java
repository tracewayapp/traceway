package com.tracewayapp.traceway.symbolication.binary;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** A table that says, per kind of entry, which attributes follow and how they are stored. */
final class DwarfAbbreviations {
    private static final int DIRECT = 1024;

    private final Entry[] direct = new Entry[DIRECT];
    private final Map<Integer, Entry> others = new HashMap<>();

    /**
     * One kind of entry.
     *
     * @param forms how each attribute is stored
     * @param constants the values that are in the table itself
     * @param slots where an entry keeps each attribute, -1 for one that is only skipped
     * @param slotOf the slot of each {@link DwarfAttribute}, -1 when the entry does not have it
     * @param slotForms the forms of the attributes that are kept
     */
    record Entry(int tag, boolean hasChildren, DwarfForm[] forms, long[] constants, byte[] slots, byte[] slotOf,
            DwarfForm[] slotForms) {
        static Entry of(int tag, boolean hasChildren, List<DwarfForm> forms, List<DwarfAttribute> attributes,
                long[] constants) {
            byte[] slots = new byte[forms.size()];
            byte[] slotOf = new byte[DwarfAttribute.values().length];
            Arrays.fill(slotOf, (byte) -1);
            List<DwarfForm> kept = new ArrayList<>();
            for (int i = 0; i < slots.length; i++) {
                DwarfAttribute attribute = attributes.get(i);
                slots[i] = -1;
                if (attribute != null && slotOf[attribute.ordinal()] < 0) {
                    slots[i] = (byte) kept.size();
                    slotOf[attribute.ordinal()] = slots[i];
                    kept.add(forms.get(i));
                }
            }
            return new Entry(tag, hasChildren, forms.toArray(DwarfForm[]::new), constants, slots, slotOf,
                    kept.toArray(DwarfForm[]::new));
        }
    }

    /** @return null for an unknown code */
    Entry get(int code) {
        return code >= 0 && code < DIRECT ? direct[code] : others.get(code);
    }

    private void put(int code, Entry entry) {
        if (code >= 0 && code < DIRECT) {
            direct[code] = entry;
        } else {
            others.put(code, entry);
        }
    }

    static DwarfAbbreviations read(DwarfCursor in) throws BinaryException {
        DwarfAbbreviations table = new DwarfAbbreviations();
        while (true) {
            int code = (int) in.varint();
            if (code == 0) {
                return table;
            }
            int start = in.position();
            checkComplete(in);
            in.moveTo(start);
            table.put(code, readEntry(in));
        }
    }

    /** A truncated entry is reported as such, whatever else is wrong with it. */
    private static void checkComplete(DwarfCursor in) throws BinaryException {
        in.varint();
        in.uint8();
        while (true) {
            long attribute = in.varint();
            long form = in.varint();
            if (attribute == 0 && form == 0) {
                return;
            }
            if (DwarfForm.of((int) form) == DwarfForm.IMPLICIT_CONST) {
                in.varint();
            }
        }
    }

    private static Entry readEntry(DwarfCursor in) throws BinaryException {
        int tag = (int) in.varint();
        boolean hasChildren = in.uint8() != 0;
        List<DwarfForm> forms = new ArrayList<>();
        List<DwarfAttribute> attributes = new ArrayList<>();
        Longs constants = new Longs();
        while (true) {
            long attribute = in.varint();
            long code = in.varint();
            if (attribute == 0 && code == 0) {
                break;
            }
            DwarfForm form = DwarfForm.of((int) code);
            if (form == null) {
                throw in.error("cannot determine class of unknown attribute form");
            }
            forms.add(form);
            attributes.add(DwarfAttribute.of((int) attribute));
            constants.add(form == DwarfForm.IMPLICIT_CONST ? in.signedVarint() : 0);
        }
        long[] values = new long[constants.size()];
        Arrays.setAll(values, constants::get);
        return Entry.of(tag, hasChildren, forms, attributes, values);
    }
}
