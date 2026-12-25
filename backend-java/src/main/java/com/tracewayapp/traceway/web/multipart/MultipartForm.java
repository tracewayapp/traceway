package com.tracewayapp.traceway.web.multipart;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.services.symbolication.upload.UploadedFile;
import com.tracewayapp.traceway.util.FileNames;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A {@code multipart/form-data} body with Go's limits: 1000 parts, 10000 headers, and 10 MB of fields and headers. Files
 * past the memory limit wait in one temporary file, which {@link #close} deletes.
 */
public final class MultipartForm implements AutoCloseable {
    static final int MAP_ENTRY_BYTES = 200;
    private static final int MAX_PARTS = 1000;
    private static final int MAX_HEADERS = 10_000;
    private static final long FIELD_BYTES = 10 << 20;
    private static final int FILE_HEADER_BYTES = 100;
    private static final int HEADERS_BYTES = 400;

    private record Field(String name, String value) {}

    private static final class File implements UploadedFile {
        private final String field;
        private final String name;
        private final long size;
        private final byte[] content;
        private final Path spilled;
        private final long offset;

        private File(String field, String name, long size, byte[] content, Path spilled, long offset) {
            this.field = field;
            this.name = name;
            this.size = size;
            this.content = content;
            this.spilled = spilled;
            this.offset = offset;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public long size() {
            return size;
        }

        @Override
        public byte[] read() throws IOException {
            if (content != null) {
                return content;
            }
            try (RandomAccessFile file = new RandomAccessFile(spilled.toFile(), "r")) {
                byte[] data = new byte[Math.toIntExact(size)];
                file.seek(offset);
                file.readFully(data);
                return data;
            }
        }
    }

    private final List<Field> fields = new ArrayList<>();
    private final List<File> files = new ArrayList<>();
    private long fileBytesInMemory;
    private long bytesLeft;
    private long headersLeft = MAX_HEADERS;
    private Path spill;
    private long spilledBytes;

    private MultipartForm(long maxMemory) {
        fileBytesInMemory = maxMemory;
        bytesLeft = maxMemory + FIELD_BYTES;
    }

    /** @param maxMemory how many bytes of files may stay in memory */
    public static MultipartForm parse(String contentType, InputStream body, int maxMemory) throws IOException {
        MediaType type = MediaType.parse(contentType);
        String boundary = type.parameter("boundary", false);
        if (!type.type().equals("multipart/form-data") || boundary.isEmpty()) {
            throw new MultipartException("request Content-Type isn't multipart/form-data");
        }
        MultipartForm form = new MultipartForm(maxMemory);
        try {
            form.read(new PartReader(body, boundary));
            return form;
        } catch (IOException | RuntimeException e) {
            form.close();
            throw e;
        }
    }

    /** The first value of a field, "" without one. */
    public String value(String name) {
        return fields.stream().filter(field -> field.name.equals(name)).map(Field::value).findFirst().orElse("");
    }

    public List<UploadedFile> files(String field) {
        return files.stream().filter(file -> file.field.equals(field)).<UploadedFile>map(file -> file).toList();
    }

    @Override
    public void close() {
        if (spill != null) {
            try {
                Files.deleteIfExists(spill);
            } catch (IOException e) {
                Log.error("deleting the temporary file of an upload", e);
            }
        }
    }

    private void read(PartReader parts) throws IOException {
        int count = 0;
        for (PartReader.Part part; (part = parts.next(bytesLeft, headersLeft)) != null; ) {
            if (++count > MAX_PARTS) {
                throw new MultipartException.TooLarge();
            }
            add(part);
        }
    }

    private void add(PartReader.Part part) throws IOException {
        String name = "";
        String fileName = "";
        try {
            MediaType disposition = MediaType.parse(part.header("content-disposition"));
            String field = disposition.parameter("name", false);
            String path = disposition.parameter("filename", true);
            name = disposition.type().equals("form-data") ? field : "";
            fileName = path.isEmpty() ? "" : FileNames.base(path);
        } catch (MultipartException e) {
            // A part that does not say what it is counts as one without a name.
        }
        if (name.isEmpty()) {
            part.body().transferTo(OutputStream.nullOutputStream());
            return;
        }
        charge(name.getBytes(StandardCharsets.UTF_8).length + MAP_ENTRY_BYTES);
        if (fileName.isEmpty()) {
            byte[] value = part.body().readNBytes((int) (bytesLeft + 1));
            charge(value.length);
            fields.add(new Field(name, new String(value, StandardCharsets.UTF_8)));
            return;
        }
        charge(headerBytes(part.headers()) + MAP_ENTRY_BYTES + FILE_HEADER_BYTES);
        headersLeft -= part.headers().values().stream().mapToInt(List::size).sum();
        files.add(file(name, fileName, part.body()));
    }

    private File file(String field, String name, InputStream body) throws IOException {
        byte[] content = body.readNBytes((int) (fileBytesInMemory + 1));
        if (content.length <= fileBytesInMemory) {
            fileBytesInMemory -= content.length;
            bytesLeft -= content.length;
            return new File(field, name, content.length, content, null, 0);
        }
        if (spill == null) {
            spill = Files.createTempFile("multipart-", null);
        }
        long offset = spilledBytes;
        try (OutputStream out = Files.newOutputStream(spill, StandardOpenOption.APPEND)) {
            out.write(content);
            spilledBytes += content.length + body.transferTo(out);
        }
        return new File(field, name, spilledBytes - offset, null, spill, offset);
    }

    private static long headerBytes(Map<String, List<String>> headers) {
        return HEADERS_BYTES + headers.entrySet().stream().mapToLong(header -> header.getKey().length() + MAP_ENTRY_BYTES
                + header.getValue().stream().mapToLong(value -> value.getBytes(StandardCharsets.UTF_8).length).sum()).sum();
    }

    private void charge(long bytes) throws MultipartException {
        bytesLeft -= bytes;
        if (bytesLeft < 0) {
            throw new MultipartException.TooLarge();
        }
    }
}
