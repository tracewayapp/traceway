package com.tracewayapp.traceway.symbolicator.binary;

import com.tracewayapp.traceway.symbolicator.Frame;
import com.tracewayapp.traceway.symbolicator.flat.AddressArtifact;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Debug information that compilers rarely write and damaged or hostile files can hold. */
class DamagedDwarfTest {
    /** Where the entries of the first unit start: behind its length, version, abbreviations and address size. */
    private static final int FIRST_ENTRY = 11;

    private static byte[] bytes(int... values) {
        byte[] bytes = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            bytes[i] = (byte) values[i];
        }
        return bytes;
    }

    private static byte[] join(byte[]... parts) {
        ByteBuffer joined = ByteBuffer.allocate(List.of(parts).stream().mapToInt(part -> part.length).sum());
        for (byte[] part : parts) {
            joined.put(part);
        }
        return joined.array();
    }

    private static byte[] int32(int value) {
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array();
    }

    private static byte[] int64(long value) {
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array();
    }

    private static byte[] unit(byte[] entries) {
        return join(int32(7 + entries.length), bytes(4, 0, 0, 0, 0, 0, 8), entries);
    }

    private static Dwarf dwarf(Map<String, byte[]> sections) throws BinaryException {
        return Dwarf.read(sections.entrySet().stream()
                .map(section -> new Dwarf.Section(section.getKey(), 0, () -> Bytes.of(section.getValue()))).toList());
    }

    /** A unit, functions that take their name from an origin, and one that has its own. */
    private static final byte[] ORIGINS = bytes(
            1, 0x11, 1, 0, 0,
            2, 0x2e, 0, 0x31, 0x13, 0, 0,
            3, 0x2e, 0, 0x03, 0x08, 0, 0,
            0);

    private static String nameAt(Dwarf dwarf, int offset) throws BinaryException {
        return dwarf.name(DwarfReader.at(dwarf, offset).next());
    }

    @Test
    void aFunctionThatIsItsOwnOriginHasNoName() throws Exception {
        int function = FIRST_ENTRY + 1;
        Dwarf dwarf = dwarf(Map.of("abbrev", ORIGINS, "info", unit(join(bytes(1, 2), int32(function), bytes(0)))));
        assertEquals("<unknown>", nameAt(dwarf, function));
    }

    /** All servers have to stop at the same entry, or their indexes differ. */
    @Test
    void readsSixtyFourEntriesForAName() throws Exception {
        int functions = 70;
        int size = 5;
        int first = FIRST_ENTRY + 1;
        byte[] entries = bytes(1);
        for (int i = 1; i < functions; i++) {
            entries = join(entries, bytes(2), int32(first + i * size));
        }
        Dwarf dwarf = dwarf(Map.of("abbrev", ORIGINS, "info", unit(join(entries, bytes(3, 'b', 'u', 'y', 0, 0)))));
        int last = functions - 1;
        assertEquals("<unknown>", nameAt(dwarf, first + (last - 64) * size));
        assertEquals("buy", nameAt(dwarf, first + (last - 63) * size));
        assertEquals("<unknown>", nameAt(dwarf, first + (last - 64) * size));
    }

    /** Compilers write one for a file that holds no functions. */
    @Test
    void aUnitWithoutChildrenDoesNotHideTheNextOne() throws Exception {
        byte[] abbreviations = bytes(
                1, 0x11, 0, 0, 0,
                2, 0x11, 1, 0x10, 0x17, 0, 0,
                3, 0x2e, 0, 0x03, 0x08, 0x11, 0x01, 0x12, 0x06, 0, 0,
                0);
        byte[] function = join(bytes(2, 0, 0, 0, 0, 3, 'b', 'u', 'y', 0), int64(0x1000), int32(16), bytes(0));
        byte[] header = bytes(1, 1, 1, 0xfb, 14, 13, 0, 1, 1, 1, 1, 0, 0, 0, 1, 0, 0, 1, 0, 'a', '.', 'c', 0, 0, 0, 0, 0);
        byte[] program = join(bytes(0, 9, 2), int64(0x1000), bytes(3, 6, 1, 2, 16, 0, 1, 1));
        byte[] lines = join(bytes(4, 0), int32(header.length), header, program);
        Dwarf dwarf = dwarf(Map.of("abbrev", abbreviations, "info", join(unit(bytes(1)), unit(function)),
                "line", join(int32(lines.length), lines)));

        byte[] artifact = SymbolFlattener.flatten(dwarf, UnaryOperator.identity()).build(AddressArtifact.Format.IOS, 0, 0, "");
        assertEquals(List.of(new Frame("buy", "a.c", 7, 0)),
                AddressArtifact.open(AddressArtifact.Format.IOS, ByteBuffer.wrap(artifact)).orElseThrow().at(0x1000));
    }
}
