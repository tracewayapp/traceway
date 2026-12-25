package com.tracewayapp.traceway.services.symbolication.upload;

import com.tracewayapp.traceway.dto.symbols.SymbolDetails;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.FileNames;
import com.tracewayapp.traceway.util.Quoting;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Keeps the symbols of apps: dSYMs, R8 mappings and Dart symbol files, told apart by what is in them. */
@Service
public class SymbolUploadService {
    private static final long MAX_FILE_BYTES = 200 << 20;
    private static final String DART_EXTENSION = ".symbols";

    private final SymbolFileReader symbolFileReader;
    private final ObjectStore objectStore;
    private final UploadListener uploadListener;

    SymbolUploadService(SymbolFileReader symbolFileReader, ObjectStore objectStore, UploadListener uploadListener) {
        this.symbolFileReader = symbolFileReader;
        this.objectStore = objectStore;
        this.uploadListener = uploadListener;
    }

    /**
     * Files of other kinds are skipped. The ones before a refused file stay stored.
     *
     * @return how many were stored
     */
    public int store(UUID projectId, SymbolDetails details, List<UploadedFile> files) {
        if (files.isEmpty()) {
            throw ApiException.badRequest("No files uploaded");
        }
        int stored = 0;
        try {
            for (UploadedFile file : files) {
                stored += store(projectId, details, file) ? 1 : 0;
            }
        } catch (IOException e) {
            throw new IllegalStateException("failed to store symbols: " + e.getMessage(), e);
        }
        return stored;
    }

    /** Whether the file is one of the kinds that are kept. */
    private boolean store(UUID projectId, SymbolDetails details, UploadedFile file) throws IOException {
        if (file.size() > MAX_FILE_BYTES) {
            throw ApiException.badRequest("File " + file.name() + " exceeds 200MB limit");
        }
        byte[] data = file.read();
        if (isMachO(data)) {
            storeIos(projectId, file.name(), data);
        } else if (R8Mappings.looksLikeOne(data)) {
            storeAndroid(projectId, details, file.name(), data);
        } else if (FileNames.extension(file.name()).equals(DART_EXTENSION)) {
            storeDart(projectId, details, file.name(), data);
        } else {
            return false;
        }
        return true;
    }

    /** One architecture or several in a fat file, in either byte order. */
    private static boolean isMachO(byte[] data) {
        if (data.length < Integer.BYTES) {
            return false;
        }
        int magic = (data[0] & 0xff) << 24 | (data[1] & 0xff) << 16 | (data[2] & 0xff) << 8 | (data[3] & 0xff);
        return switch (magic) {
            case 0xfeedface, 0xfeedfacf, 0xcefaedfe, 0xcffaedfe, 0xcafebabe, 0xbebafeca -> true;
            default -> false;
        };
    }

    private void storeIos(UUID projectId, String name, byte[] data) throws IOException {
        List<String> uuids;
        try {
            uuids = symbolFileReader.machOUuids(data);
        } catch (IOException e) {
            throw ApiException.invalid(name + " is not a valid dSYM: " + e.getMessage());
        }
        for (String uuid : uuids) {
            String key = SymbolKeys.iosSymbols(projectId, uuid);
            objectStore.write(key, data);
            uploadListener.iosSymbolsStored(key);
        }
    }

    private void storeAndroid(UUID projectId, SymbolDetails details, String name, byte[] data) throws IOException {
        String uuid = details.proguardUuid();
        if (uuid.isEmpty()) {
            throw ApiException.badRequest("no proguard_uuid for " + name + "; pass a 'proguard_uuid' field (the build UUID)");
        }
        if (SymbolKeys.normalizeProguardUuid(uuid).isEmpty()) {
            throw ApiException.invalid("invalid proguard_uuid " + Quoting.quote(uuid) + " for " + name);
        }
        if (!R8Mappings.namesAClass(data)) {
            throw ApiException.invalid(name + " is not a valid R8/ProGuard mapping");
        }
        String key = SymbolKeys.androidMapping(projectId, uuid);
        objectStore.write(key, data);
        uploadListener.androidMappingStored(key);
    }

    private void storeDart(UUID projectId, SymbolDetails details, String name, byte[] data) throws IOException {
        String arch = details.arch().isEmpty() ? archOf(name) : details.arch();
        if (arch.isEmpty()) {
            throw ApiException.badRequest("cannot determine arch for " + name + "; pass an 'arch' field");
        }
        if (!SymbolKeys.isValidDartArch(arch)) {
            throw ApiException.badRequest("invalid arch " + Quoting.quote(arch) + " for " + name
                    + "; expected an architecture token like arm64, x64, arm, or ia32");
        }
        String key = SymbolKeys.dartSymbols(projectId, dartDebugId(details, name, data), arch);
        objectStore.write(key, data);
        uploadListener.dartSymbolsStored(key);
    }

    /** {@code app.android-arm64.symbols} is for arm64. */
    private static String archOf(String name) {
        String base = name.endsWith(DART_EXTENSION) ? name.substring(0, name.length() - DART_EXTENSION.length()) : name;
        int dash = base.lastIndexOf('-');
        return dash < 0 ? "" : base.substring(dash + 1);
    }

    /** The build id in the file, else the one sent with it: iOS builds of Flutter have none in the file. */
    private String dartDebugId(SymbolDetails details, String name, byte[] data) {
        String note;
        try {
            note = SymbolKeys.normalizeDebugId(symbolFileReader.dartBuildId(data));
        } catch (IOException e) {
            throw ApiException.invalid(name + " is not a valid Dart symbols file: " + e.getMessage());
        }
        String sent = SymbolKeys.normalizeDebugId(details.debugId());
        if (!note.isEmpty() && !sent.isEmpty() && !sent.equals(note)) {
            throw ApiException.invalid("debug_id " + sent + " does not match the build-id note " + note + " in " + name);
        }
        if (note.isEmpty() && sent.isEmpty()) {
            throw ApiException.badRequest("no debug_id for " + name
                    + "; the file has no build-id note, so pass a 'debug_id' field (the Mach-O UUID)");
        }
        return note.isEmpty() ? sent : note;
    }
}
