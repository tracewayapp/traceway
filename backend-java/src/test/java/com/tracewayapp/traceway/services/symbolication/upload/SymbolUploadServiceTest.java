package com.tracewayapp.traceway.services.symbolication.upload;

import com.tracewayapp.traceway.dto.symbols.SymbolDetails;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SymbolUploadServiceTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final String BUILD = "11111111-2222-4333-8444-555555555555";
    private static final SymbolDetails NOTHING = new SymbolDetails("", "", "");
    private static final String MAPPING = "com.example.Checkout -> a.b:\n    void pay() -> a\n";

    private final List<String> written = new ArrayList<>();
    private final List<String> told = new ArrayList<>();

    private record Upload(String name, byte[] read) implements UploadedFile {
        Upload(String name, String content) {
            this(name, content.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public long size() {
            return read.length;
        }
    }

    private final class Written implements ObjectStore {
        @Override
        public void write(String key, byte[] data) {
            written.add(key);
        }

        @Override
        public byte[] read(String key) throws NotFoundException {
            throw new NotFoundException();
        }

        @Override
        public void delete(String key) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class Unreadable extends SymbolFileReader {
        @Override
        String dartBuildId(byte[] data) throws IOException {
            throw new IOException("bad magic number");
        }

        @Override
        List<String> machOUuids(byte[] data) throws IOException {
            throw new IOException("invalid magic number");
        }
    }

    private int store(SymbolDetails details, UploadedFile... files) {
        UploadListener listener = new UploadListener() {
            @Override
            public void androidMappingStored(String key) {
                told.add(key);
            }
        };
        return new SymbolUploadService(new Unreadable(), new Written(), listener).store(PROJECT, details, List.of(files));
    }

    private ApiException refusal(SymbolDetails details, UploadedFile... files) {
        return assertThrows(ApiException.class, () -> store(details, files));
    }

    @Test
    void storesAMappingUnderItsBuildAndSkipsOtherFiles() {
        assertEquals(1, store(new SymbolDetails(BUILD, "", ""), new Upload("notes.md", "hello"), new Upload("mapping.txt", MAPPING)));
        assertEquals(List.of(SymbolKeys.androidMapping(PROJECT, BUILD)), written);
        assertEquals(written, told);
    }

    @Test
    void keepsWhatCameBeforeARefusedFile() {
        SymbolDetails details = new SymbolDetails(BUILD, "", "");
        ApiException refusal = refusal(details, new Upload("mapping.txt", MAPPING), new Upload("app.symbols", "no symbols"));
        assertEquals("cannot determine arch for app.symbols; pass an 'arch' field", refusal.getMessage());
        assertEquals(List.of(SymbolKeys.androidMapping(PROJECT, BUILD)), written);
    }

    @Test
    void needsTheBuildOfAMapping() {
        ApiException missing = refusal(NOTHING, new Upload("mapping.txt", MAPPING));
        assertEquals(400, missing.status());
        assertEquals("no proguard_uuid for mapping.txt; pass a 'proguard_uuid' field (the build UUID)", missing.getMessage());
        ApiException unreadable = refusal(new SymbolDetails("zzz", "", ""), new Upload("mapping.txt", MAPPING));
        assertEquals(422, unreadable.status());
        assertEquals("invalid proguard_uuid \"zzz\" for mapping.txt", unreadable.getMessage());
    }

    @Test
    void refusesSymbolsItCannotRead() {
        ApiException refusal = refusal(NOTHING, new Upload("app.android-arm64.symbols", "no symbols"));
        assertEquals(422, refusal.status());
        assertEquals("app.android-arm64.symbols is not a valid Dart symbols file: bad magic number", refusal.getMessage());
    }

    @Test
    void refusesAnUploadWithoutFiles() {
        assertEquals("No files uploaded", refusal(NOTHING).getMessage());
    }
}
