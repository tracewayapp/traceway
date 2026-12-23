package com.tracewayapp.traceway.symbolication.binary;

/** The attributes symbolication needs; the others are only skipped. */
enum DwarfAttribute {
    SIBLING(0x01),
    NAME(0x03),
    LINE_TABLE(0x10),
    LOW_PC(0x11),
    HIGH_PC(0x12),
    DIRECTORY(0x1B),
    ABSTRACT_ORIGIN(0x31),
    SPECIFICATION(0x47),
    ENTRY_PC(0x52),
    RANGES(0x55),
    CALL_COLUMN(0x57),
    CALL_FILE(0x58),
    CALL_LINE(0x59),
    STRING_OFFSETS_BASE(0x72),
    ADDRESS_BASE(0x73),
    RANGE_LISTS_BASE(0x74);

    private static final DwarfAttribute[] BY_CODE = new DwarfAttribute[0x75];

    static {
        for (DwarfAttribute attribute : values()) {
            BY_CODE[attribute.code] = attribute;
        }
    }

    private final int code;

    DwarfAttribute(int code) {
        this.code = code;
    }

    /** @return null for one that is not needed */
    static DwarfAttribute of(int code) {
        return code >= 0 && code < BY_CODE.length ? BY_CODE[code] : null;
    }
}
