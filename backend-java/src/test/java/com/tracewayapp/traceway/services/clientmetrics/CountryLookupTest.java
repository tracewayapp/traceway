package com.tracewayapp.traceway.services.clientmetrics;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CountryLookupTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource(quoteCharacter = '\'', value = {
        "'', 81.2.69.160, DE",
        "'', 203.0.113.9, AU",
        "'', ::ffff:81.2.69.160, DE",
        "'', 8.8.8.8, ''",
        "'', not an address, ''",
        "fr, 81.2.69.160, FR",
        "XX, 81.2.69.160, DE",
        "T1, 8.8.8.8, ''",
        "<script>, 203.0.113.9, AU"})
    void aUsableHeaderWinsOverTheDatabase(String sent, String ip, String country) throws IOException {
        CountryLookup lookup = new CountryLookup("CF-IPCountry", database(Map.of(81, "DE", 203, "au")).toString());
        assertEquals(country, lookup.country(name -> name.equals("CF-IPCountry") ? sent : "", ip));
    }

    @Test
    void withoutASourceThereIsNoCountry() throws IOException {
        assertEquals("", new CountryLookup("", "").country(name -> "DE", "81.2.69.160"));
    }

    @Test
    void refusesAFileItCannotRead() throws IOException {
        assertThrows(IOException.class, () -> new CountryLookup("", directory.resolve("missing.mmdb").toString()));
        Path text = Files.writeString(directory.resolve("text.mmdb"), "not a database");
        assertThrows(IOException.class, () -> new CountryLookup("", text.toString()));
    }

    /** The smallest MaxMind file a reader accepts: one IPv4 /8 per entry. */
    private Path database(Map<Integer, String> networks) throws IOException {
        Section data = new Section();
        Map<Integer, Integer> offsets = new TreeMap<>();
        networks.forEach((first, code) -> {
            offsets.put(first, data.size());
            data.map(1).text("country").map(1).text("iso_code").text(code);
        });
        // A child is a node index, -1 for nothing, or -2 - offset for data.
        List<int[]> nodes = new ArrayList<>(List.of(new int[] {-1, -1}));
        offsets.forEach((first, offset) -> {
            int at = 0;
            for (int bit = 7; bit > 0; bit--) {
                int side = first >> bit & 1;
                if (nodes.get(at)[side] < 0) {
                    nodes.add(new int[] {-1, -1});
                    nodes.get(at)[side] = nodes.size() - 1;
                }
                at = nodes.get(at)[side];
            }
            nodes.get(at)[first & 1] = -2 - offset;
        });
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        for (int[] node : nodes) {
            for (int next : node) {
                int value = next >= 0 ? next : next == -1 ? nodes.size() : nodes.size() + 16 - 2 - next;
                file.write(value >> 16);
                file.write(value >> 8);
                file.write(value);
            }
        }
        file.writeBytes(new byte[16]);
        file.writeBytes(data.toByteArray());
        file.writeBytes("\u00ab\u00cd\u00efMaxMind.com".getBytes(StandardCharsets.ISO_8859_1));
        file.writeBytes(new Section().map(9)
                .text("binary_format_major_version").number(5, 2)
                .text("binary_format_minor_version").number(5, 0)
                .text("build_epoch").number(9, 1_700_000_000)
                .text("database_type").text("Test-Country")
                .text("description").map(0)
                .text("ip_version").number(5, 4)
                .text("languages").control(11, 0)
                .text("node_count").number(6, nodes.size())
                .text("record_size").number(5, 24).toByteArray());
        return Files.write(directory.resolve("country.mmdb"), file.toByteArray());
    }

    private static final class Section extends ByteArrayOutputStream {
        private Section control(int kind, int size) {
            if (kind > 7) {
                write(size);
                write(kind - 7);
            } else {
                write(kind << 5 | size);
            }
            return this;
        }

        Section map(int size) {
            return control(7, size);
        }

        Section text(String text) {
            control(2, text.length());
            writeBytes(text.getBytes(StandardCharsets.UTF_8));
            return this;
        }

        Section number(int kind, long value) {
            int size = Math.max(1, (64 - Long.numberOfLeadingZeros(value) + 7) / 8);
            control(kind, size);
            for (int shift = (size - 1) * 8; shift >= 0; shift -= 8) {
                write((int) (value >> shift));
            }
            return this;
        }
    }
}
