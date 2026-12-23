package com.tracewayapp.traceway.symbolication.binary;

/** How the value of an attribute is stored. */
enum DwarfForm {
    ADDR(0x01),
    BLOCK2(0x03),
    BLOCK4(0x04),
    DATA2(0x05),
    DATA4(0x06),
    DATA8(0x07),
    STRING(0x08),
    BLOCK(0x09),
    BLOCK1(0x0A),
    DATA1(0x0B),
    FLAG(0x0C),
    SDATA(0x0D),
    STRP(0x0E),
    UDATA(0x0F),
    REF_ADDR(0x10),
    REF1(0x11),
    REF2(0x12),
    REF4(0x13),
    REF8(0x14),
    REF_UDATA(0x15),
    INDIRECT(0x16),
    SEC_OFFSET(0x17),
    EXPRLOC(0x18),
    FLAG_PRESENT(0x19),
    STRX(0x1A),
    ADDRX(0x1B),
    REF_SUP4(0x1C),
    STRP_SUP(0x1D),
    DATA16(0x1E),
    LINE_STRP(0x1F),
    REF_SIG8(0x20),
    IMPLICIT_CONST(0x21),
    LOCLISTX(0x22),
    RNGLISTX(0x23),
    REF_SUP8(0x24),
    STRX1(0x25),
    STRX2(0x26),
    STRX3(0x27),
    STRX4(0x28),
    ADDRX1(0x29),
    ADDRX2(0x2A),
    ADDRX3(0x2B),
    ADDRX4(0x2C),
    GNU_REF_ALT(0x1F20),
    GNU_STRP_ALT(0x1F21);

    private static final DwarfForm[] BY_CODE = new DwarfForm[0x2D];

    static {
        for (DwarfForm form : values()) {
            if (form.code < BY_CODE.length) {
                BY_CODE[form.code] = form;
            }
        }
    }

    private final int code;

    DwarfForm(int code) {
        this.code = code;
    }

    /** @return null for an unknown one */
    static DwarfForm of(int code) {
        if (code >= 0 && code < BY_CODE.length) {
            return BY_CODE[code];
        }
        return code == GNU_REF_ALT.code ? GNU_REF_ALT : code == GNU_STRP_ALT.code ? GNU_STRP_ALT : null;
    }

    boolean isAddress() {
        return switch (this) {
            case ADDR, ADDRX, ADDRX1, ADDRX2, ADDRX3, ADDRX4 -> true;
            default -> false;
        };
    }

    boolean isConstant() {
        return switch (this) {
            case DATA1, DATA2, DATA4, DATA8, SDATA, UDATA, DATA16, IMPLICIT_CONST -> true;
            default -> false;
        };
    }
}
