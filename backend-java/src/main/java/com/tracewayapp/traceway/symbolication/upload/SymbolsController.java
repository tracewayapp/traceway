package com.tracewayapp.traceway.symbolication.upload;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.multipart.MultipartForm;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.GoPath;
import com.tracewayapp.traceway.util.GoQuote;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** {@code symbols.controller.go}: dSYMs, R8 mappings and Dart symbol files, told apart by what is in them. */
@Singleton
public final class SymbolsController {
    private static final long MAX_FILE_BYTES = 200 << 20;
    private static final String DART_EXTENSION = ".symbols";

    private final SymbolFileReader symbolFileReader;
    private final ObjectStore objectStore;
    private final UploadListener uploadListener;

    @Inject
    SymbolsController(SymbolFileReader symbolFileReader, ObjectStore objectStore, UploadListener uploadListener) {
        this.symbolFileReader = symbolFileReader;
        this.objectStore = objectStore;
        this.uploadListener = uploadListener;
    }

    /** Why a file is refused, and with which status. */
    private static final class RefusedException extends Exception {
        private final int status;

        RefusedException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** Files of other kinds are skipped. The ones before a refused file stay stored. */
    public void upload(Ctx c) {
        try (MultipartForm form = UploadForm.read(c, UploadForm.MAX_BYTES)) {
            if (form == null) {
                return;
            }
            List<MultipartForm.File> files = form.files("files");
            if (files.isEmpty()) {
                c.json(400, GoJson.error("No files uploaded"));
                return;
            }
            int uploaded = 0;
            for (MultipartForm.File file : files) {
                uploaded += store(AuthContext.projectId(c), form, file) ? 1 : 0;
            }
            c.json(200, Map.of("uploaded", uploaded));
        } catch (RefusedException e) {
            c.json(e.status, GoJson.error(e.getMessage()));
        } catch (IOException e) {
            c.abortWithError(500, new IOException("failed to store symbols: " + e.getMessage(), e));
        }
    }

    /** Whether the file is one of the kinds that are kept. */
    private boolean store(UUID projectId, MultipartForm form, MultipartForm.File file) throws RefusedException, IOException {
        if (file.size() > MAX_FILE_BYTES) {
            throw new RefusedException(400, "File " + file.name() + " exceeds 200MB limit");
        }
        byte[] data = file.read();
        if (isMachO(data)) {
            storeIos(projectId, file.name(), data);
        } else if (R8Mappings.looksLikeOne(data)) {
            storeAndroid(projectId, form, file.name(), data);
        } else if (GoPath.extension(file.name()).equals(DART_EXTENSION)) {
            storeDart(projectId, form, file.name(), data);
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

    private void storeIos(UUID projectId, String name, byte[] data) throws RefusedException, IOException {
        List<String> uuids;
        try {
            uuids = symbolFileReader.machOUuids(data);
        } catch (IOException e) {
            throw new RefusedException(422, name + " is not a valid dSYM: " + e.getMessage());
        }
        for (String uuid : uuids) {
            String key = SymbolKeys.iosSymbols(projectId, uuid);
            objectStore.write(key, data);
            uploadListener.iosSymbolsStored(key);
        }
    }

    private void storeAndroid(UUID projectId, MultipartForm form, String name, byte[] data)
            throws RefusedException, IOException {
        String uuid = form.value("proguard_uuid");
        if (uuid.isEmpty()) {
            throw new RefusedException(400, "no proguard_uuid for " + name + "; pass a 'proguard_uuid' field (the build UUID)");
        }
        if (SymbolKeys.normalizeProguardUuid(uuid).isEmpty()) {
            throw new RefusedException(422, "invalid proguard_uuid " + GoQuote.quote(uuid) + " for " + name);
        }
        if (!R8Mappings.namesAClass(data)) {
            throw new RefusedException(422, name + " is not a valid R8/ProGuard mapping");
        }
        String key = SymbolKeys.androidMapping(projectId, uuid);
        objectStore.write(key, data);
        uploadListener.androidMappingStored(key);
    }

    private void storeDart(UUID projectId, MultipartForm form, String name, byte[] data) throws RefusedException, IOException {
        String arch = form.value("arch").isEmpty() ? archOf(name) : form.value("arch");
        if (arch.isEmpty()) {
            throw new RefusedException(400, "cannot determine arch for " + name + "; pass an 'arch' field");
        }
        if (!SymbolKeys.isValidDartArch(arch)) {
            throw new RefusedException(400, "invalid arch " + GoQuote.quote(arch) + " for " + name
                    + "; expected an architecture token like arm64, x64, arm, or ia32");
        }
        String key = SymbolKeys.dartSymbols(projectId, dartDebugId(form, name, data), arch);
        objectStore.write(key, data);
        uploadListener.dartSymbolsStored(key);
    }

    /** The build id in the file, else the one sent with it: iOS builds of Flutter have none in the file. */
    private String dartDebugId(MultipartForm form, String name, byte[] data) throws RefusedException {
        String note;
        try {
            note = SymbolKeys.normalizeDebugId(symbolFileReader.dartBuildId(data));
        } catch (IOException e) {
            throw new RefusedException(422, name + " is not a valid Dart symbols file: " + e.getMessage());
        }
        String sent = SymbolKeys.normalizeDebugId(form.value("debug_id"));
        if (!note.isEmpty() && !sent.isEmpty() && !sent.equals(note)) {
            throw new RefusedException(422, "debug_id " + sent + " does not match the build-id note " + note + " in " + name);
        }
        if (note.isEmpty() && sent.isEmpty()) {
            throw new RefusedException(400, "no debug_id for " + name
                    + "; the file has no build-id note, so pass a 'debug_id' field (the Mach-O UUID)");
        }
        return note.isEmpty() ? sent : note;
    }

    /** {@code app.android-arm64.symbols} is for arm64. */
    private static String archOf(String name) {
        String base = name.endsWith(DART_EXTENSION) ? name.substring(0, name.length() - DART_EXTENSION.length()) : name;
        int dash = base.lastIndexOf('-');
        return dash < 0 ? "" : base.substring(dash + 1);
    }
}
