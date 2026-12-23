package com.tracewayapp.traceway.ingest.client;

import com.maxmind.db.MaxMindDbConstructor;
import com.maxmind.db.MaxMindDbParameter;
import com.maxmind.db.Reader;
import com.tracewayapp.traceway.config.Env;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.http.IpAddresses;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;

/**
 * Which country a request came from, from two optional sources: a header a trusted proxy sets (a CDN knows the country of
 * every request) and a country database in MaxMind DB format. Without either the answer is empty.
 */
public final class CountryLookup {
    private static final long RELOAD_CHECK_NANOS = Duration.ofHours(1).toNanos();

    /** The part of a database entry that is read. */
    public record Entry(@MaxMindDbParameter(name = "country") Country country) {
        @MaxMindDbConstructor
        public Entry {}
    }

    public record Country(@MaxMindDbParameter(name = "iso_code") String isoCode) {
        @MaxMindDbConstructor
        public Country {}
    }

    private record Database(Reader reader, FileTime modified) {}

    private final String header;
    private final String path;
    private final AtomicLong checked = new AtomicLong(System.nanoTime());
    private volatile Database database;

    /**
     * @param header trusted as it is, so only safe when every request passes a proxy that overwrites it
     * @throws IOException for a database that cannot be read: a configured source that silently does nothing would look like
     *     no traffic from anywhere
     */
    CountryLookup(String header, String path) throws IOException {
        this.header = header.trim();
        this.path = path.trim();
        if (!this.path.isEmpty()) {
            load();
        }
    }

    static CountryLookup fromEnvironment() {
        String header = Env.get("GEOIP_COUNTRY_HEADER");
        try {
            return new CountryLookup(header, Env.get("GEOIP_DB_PATH"));
        } catch (IOException e) {
            Log.logf("WARNING: country lookup is off: %s", e.getMessage());
            try {
                return new CountryLookup(header, "");
            } catch (IOException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    /** Reads the file into memory, since an operator replaces it in place while lookups go on. */
    private synchronized void load() throws IOException {
        FileTime modified;
        byte[] data;
        try {
            modified = Files.getLastModifiedTime(Path.of(path));
            if (database != null && modified.equals(database.modified())) {
                return;
            }
            data = Files.readAllBytes(Path.of(path));
        } catch (NoSuchFileException e) {
            throw new IOException("GEOIP_DB_PATH: stat " + path + ": no such file or directory", e);
        } catch (IOException e) {
            throw new IOException("GEOIP_DB_PATH: " + e.getMessage(), e);
        }
        try {
            database = new Database(new Reader(new ByteArrayInputStream(data)), modified);
        } catch (IOException | RuntimeException e) {
            throw new IOException("GEOIP_DB_PATH " + path + " is not a MaxMind DB file: " + e.getMessage(), e);
        }
    }

    /** The ISO 3166-1 alpha-2 code of a request, or "" when it is not known. */
    public String country(UnaryOperator<String> headers, String ip) {
        String sent = header.isEmpty() ? "" : normalize(headers.apply(header));
        if (!sent.isEmpty()) {
            return sent;
        }
        Database current = database;
        if (current == null) {
            return "";
        }
        reloadWhenDue();
        byte[] address = IpAddresses.parse(ip);
        if (address == null) {
            return "";
        }
        try {
            // An IPv4-mapped address becomes an IPv4 one here.
            Entry entry = current.reader().get(InetAddress.getByAddress(address), Entry.class);
            return entry == null || entry.country() == null || entry.country().isoCode() == null
                    ? "" : normalize(entry.country().isoCode());
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    private void reloadWhenDue() {
        long now = System.nanoTime();
        long last = checked.get();
        if (now - last < RELOAD_CHECK_NANOS || !checked.compareAndSet(last, now)) {
            return;
        }
        Thread.ofVirtual().name("geoip-reload").start(() -> {
            try {
                load();
            } catch (IOException e) {
                Log.error("geoip: reloading the country database", e);
            }
        });
    }

    private static String normalize(String code) {
        String upper = code.trim().toUpperCase(Locale.ROOT);
        boolean isCountry = upper.length() == 2 && isLetter(upper.charAt(0)) && isLetter(upper.charAt(1));
        // XX is Cloudflare's "unknown".
        return isCountry && !upper.equals("XX") ? upper : "";
    }

    private static boolean isLetter(char c) {
        return c >= 'A' && c <= 'Z';
    }
}
