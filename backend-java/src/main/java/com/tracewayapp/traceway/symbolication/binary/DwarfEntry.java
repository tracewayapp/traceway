package com.tracewayapp.traceway.symbolication.binary;

/** An entry of the debug information: a unit, a function, a block. Holds the attributes of {@link DwarfAttribute}. */
final class DwarfEntry {
    static final int LEXICAL_BLOCK = 0x0B;
    static final int COMPILE_UNIT = 0x11;
    static final int INLINED_SUBROUTINE = 0x1D;
    static final int SUBPROGRAM = 0x2E;
    static final int PARTIAL_UNIT = 0x3C;

    /** What ends the children of an entry. */
    static final DwarfEntry END = new DwarfEntry(null, 0, null, null, null);

    private final DwarfUnit unit;
    private final int offset;
    private final DwarfAbbreviations.Entry kind;
    private final DwarfForm[] forms;
    private final long[] values;

    private DwarfEntry(DwarfUnit unit, int offset, DwarfAbbreviations.Entry kind, DwarfForm[] forms, long[] values) {
        this.unit = unit;
        this.offset = offset;
        this.kind = kind;
        this.forms = forms;
        this.values = values;
    }

    DwarfUnit unit() {
        return unit;
    }

    int offset() {
        return offset;
    }

    int tag() {
        return kind == null ? 0 : kind.tag();
    }

    boolean isUnit() {
        return tag() == COMPILE_UNIT || tag() == PARTIAL_UNIT;
    }

    boolean isFunction() {
        return tag() == SUBPROGRAM || tag() == INLINED_SUBROUTINE;
    }

    boolean hasChildren() {
        return kind != null && kind.hasChildren();
    }

    /** How the attribute is stored; null when the entry does not have it. */
    DwarfForm form(DwarfAttribute attribute) {
        int slot = kind == null ? -1 : kind.slotOf()[attribute.ordinal()];
        return slot < 0 ? null : forms[slot];
    }

    long value(DwarfAttribute attribute) {
        return values[kind.slotOf()[attribute.ordinal()]];
    }

    /** Whether the attribute is there and holds an address or another unsigned number. */
    boolean isUnsigned(DwarfAttribute attribute) {
        DwarfForm form = form(attribute);
        return form != null && (form.isAddress() || switch (form) {
            case REF_SIG8, REF_SUP8, LOCLISTX, RNGLISTX -> true;
            default -> false;
        });
    }

    /** Whether the attribute is there and holds a plain number or an offset into another section. */
    boolean isNumber(DwarfAttribute attribute) {
        DwarfForm form = form(attribute);
        return form != null && (form.isConstant() && form != DwarfForm.DATA16 || switch (form) {
            case SEC_OFFSET, GNU_REF_ALT, GNU_STRP_ALT -> true;
            default -> false;
        });
    }

    long numberOrZero(DwarfAttribute attribute) {
        return isNumber(attribute) ? value(attribute) : 0;
    }

    /** Whether the attribute is there and names another entry. */
    boolean isReference(DwarfAttribute attribute) {
        DwarfForm form = form(attribute);
        return form != null && switch (form) {
            case REF_ADDR, REF1, REF2, REF4, REF8, REF_UDATA -> true;
            default -> false;
        };
    }

    /** The text of the attribute, "" when it has none. */
    String text(DwarfAttribute attribute) {
        DwarfForm form = form(attribute);
        Bytes section = form == null ? null : switch (form) {
            case STRING -> unit.dwarf().info();
            case LINE_STRP -> unit.dwarf().lineStrings();
            case STRP, STRX, STRX1, STRX2, STRX3, STRX4 -> unit.dwarf().strings();
            default -> null;
        };
        if (section == null) {
            return "";
        }
        int start = (int) value(attribute);
        return section.text(start, section.indexOfZero(start));
    }

    static DwarfEntry read(DwarfUnit unit, DwarfCursor in) throws BinaryException {
        int offset = in.position();
        int code = (int) in.varint();
        if (code == 0) {
            return END;
        }
        DwarfAbbreviations.Entry kind = unit.abbreviations().get(code);
        if (kind == null) {
            throw in.error("unknown abbreviation table index");
        }
        DwarfForm[] forms = kind.slotForms();
        long[] values = new long[forms.length];
        for (int i = 0; i < kind.forms().length; i++) {
            DwarfForm form = kind.forms()[i];
            int slot = kind.slots()[i];
            if (form == DwarfForm.INDIRECT) {
                form = DwarfForm.of((int) in.varint());
                if (form == null || form == DwarfForm.INDIRECT) {
                    throw in.error("cannot determine class of unknown attribute form");
                }
                if (slot >= 0) {
                    forms = forms == kind.slotForms() ? forms.clone() : forms;
                    forms[slot] = form;
                }
            }
            long value = form == DwarfForm.IMPLICIT_CONST ? kind.constants()[i] : value(unit, form, in);
            if (slot >= 0) {
                values[slot] = value;
            }
        }
        return new DwarfEntry(unit, offset, kind, forms, values);
    }

    /** Reads a value; for a text, where it is in its section. */
    private static long value(DwarfUnit unit, DwarfForm form, DwarfCursor in) throws BinaryException {
        return switch (form) {
            case ADDR -> in.address(unit.addressBytes());
            case ADDRX -> unit.address(in.varint());
            case ADDRX1 -> unit.address(in.uint8());
            case ADDRX2 -> unit.address(in.uint16());
            case ADDRX3 -> unit.address(in.uint24());
            case ADDRX4 -> unit.address(in.uint32());
            case BLOCK1 -> in.skip(in.uint8());
            case BLOCK2 -> in.skip(in.uint16());
            case BLOCK4 -> in.skip(in.uint32());
            case BLOCK, EXPRLOC -> in.skip(in.varint());
            case DATA1, FLAG -> in.uint8();
            case DATA2 -> in.uint16();
            case DATA4, REF_SUP4 -> in.uint32();
            case DATA8, REF_SIG8, REF_SUP8 -> in.int64();
            case DATA16 -> in.skip(16);
            case SDATA -> in.signedVarint();
            case UDATA, LOCLISTX -> in.varint();
            case FLAG_PRESENT -> 1;
            case REF_ADDR -> unit.version() == 2 ? in.address(unit.addressBytes()) & 0xFFFFFFFFL
                    : in.offset(unit.isWide()) & 0xFFFFFFFFL;
            case REF1 -> unit.reference(in.uint8());
            case REF2 -> unit.reference(in.uint16());
            case REF4 -> unit.reference(in.uint32());
            case REF8 -> unit.reference(in.int64());
            case REF_UDATA -> unit.reference(in.varint());
            case STRING -> in.skipText();
            case STRP -> unit.dwarf().string(in.offset(unit.isWide()));
            case LINE_STRP -> unit.dwarf().lineString(in.offset(unit.isWide()));
            case STRX -> unit.string(in.varint());
            case STRX1 -> unit.string(in.uint8());
            case STRX2 -> unit.string(in.uint16());
            case STRX3 -> unit.string(in.uint24());
            case STRX4 -> unit.string(in.uint32());
            case STRP_SUP, SEC_OFFSET, GNU_REF_ALT, GNU_STRP_ALT -> in.offset(unit.isWide());
            case RNGLISTX -> unit.rangeList(in.varint());
            case INDIRECT, IMPLICIT_CONST -> throw in.error("unknown entry attr format");
        };
    }
}
