package com.tracewayapp.traceway.symbolication.binary;

import java.util.Set;

/** The relocations that put the plain address of a symbol into debug information, per machine. */
enum ElfRelocation {
    X86_64(62, true, 24, Set.of(1), Set.of(10)),
    I386(3, false, 8, Set.of(), Set.of(1)),
    ARM(40, false, 8, Set.of(), Set.of(2)),
    AARCH64(183, true, 24, Set.of(257), Set.of(258)),
    PPC(20, false, 12, Set.of(), Set.of(1)),
    PPC64(21, true, 24, Set.of(38), Set.of(1)),
    MIPS(8, false, 8, Set.of(), Set.of(2)),
    MIPS64(8, true, 24, Set.of(18), Set.of(2)),
    LOONGARCH(258, true, 24, Set.of(2), Set.of(1)),
    RISCV(243, true, 24, Set.of(2), Set.of(1)),
    S390(22, true, 24, Set.of(22), Set.of(4)),
    SPARC(43, true, 24, Set.of(32, 54), Set.of(3, 23));

    private final int machine;
    private final boolean wide;
    private final int entryBytes;
    private final Set<Integer> eightBytes;
    private final Set<Integer> fourBytes;

    ElfRelocation(int machine, boolean wide, int entryBytes, Set<Integer> eightBytes, Set<Integer> fourBytes) {
        this.machine = machine;
        this.wide = wide;
        this.entryBytes = entryBytes;
        this.eightBytes = eightBytes;
        this.fourBytes = fourBytes;
    }

    static ElfRelocation of(int machine, boolean wide) throws BinaryException {
        for (ElfRelocation kind : values()) {
            if (kind.machine == machine && kind.wide == wide) {
                return kind;
            }
        }
        throw new BinaryException("applyRelocations: not implemented");
    }

    int entryBytes() {
        return entryBytes;
    }

    /** The others add to what the section already has. */
    boolean hasAddend() {
        return entryBytes != 8;
    }

    long symbol(long info, boolean bigEndian) {
        if (!wide) {
            return info >>> 8;
        }
        return this == MIPS64 && !bigEndian ? info & 0xFFFFFFFFL : info >>> 32;
    }

    /** How many bytes to change, 0 for a kind of relocation that is left out. */
    int size(long info, boolean bigEndian) {
        int type;
        if (this == MIPS64 && !bigEndian) {
            type = (int) (info >>> 56);
        } else {
            type = (int) info & (wide && this != MIPS64 && this != SPARC ? 0xFFFF : 0xFF);
        }
        return eightBytes.contains(type) ? Long.BYTES : fourBytes.contains(type) ? Integer.BYTES : 0;
    }
}
