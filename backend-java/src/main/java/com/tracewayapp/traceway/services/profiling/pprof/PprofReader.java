package com.tracewayapp.traceway.services.profiling.pprof;

import com.tracewayapp.traceway.util.GzipReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;

/** Reads a pprof upload: the protobuf format, gzipped or not, and the text and binary formats that came before it. */
public final class PprofReader {
    private interface Format {
        PprofProfile read(byte[] data) throws PprofException;
    }

    /** In the order google/pprof tries them. */
    private static final Format[] LEGACY = {
            CpuProfileReader::read,
            AddressProfiles::readHeap,
            AddressProfiles::readGoCount,
            AddressProfiles::readThreads,
            AddressProfiles::readContention,
            JavaProfileReader::read,
    };

    private PprofReader() {}

    public static PprofProfile read(byte[] upload) throws PprofException {
        byte[] data = gunzip(upload);
        ProtoProfile profile;
        try {
            if (data.length == 0) {
                throw new PprofException("empty input file");
            }
            try {
                profile = ProtoProfile.read(data);
            } catch (WireReader.WireException e) {
                return readLegacy(data);
            }
        } catch (PprofException e) {
            throw new PprofException("parsing profile: " + e.getMessage(), e);
        }
        try {
            return profile.resolve();
        } catch (PprofException e) {
            throw new PprofException("malformed profile: " + e.getMessage(), e);
        }
    }

    private static byte[] gunzip(byte[] upload) throws PprofException {
        if (upload.length < 2 || upload[0] != 0x1f || (upload[1] & 0xff) != 0x8b) {
            return upload;
        }
        try (GzipReader content = new GzipReader(new ByteArrayInputStream(upload))) {
            return content.readAllBytes();
        } catch (IOException e) {
            throw new PprofException("decompressing profile: " + e.getMessage(), e);
        }
    }

    private static PprofProfile readLegacy(byte[] data) throws PprofException {
        PprofException unrecognized = null;
        for (Format format : LEGACY) {
            try {
                return format.read(data);
            } catch (PprofException.UnrecognizedException e) {
                unrecognized = e;
            }
        }
        throw unrecognized;
    }
}
