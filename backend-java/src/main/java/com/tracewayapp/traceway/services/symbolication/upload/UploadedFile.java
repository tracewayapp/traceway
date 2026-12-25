package com.tracewayapp.traceway.services.symbolication.upload;

import java.io.IOException;

/** A file of an upload. It may wait on disk, so its contents are read when they are needed. */
public interface UploadedFile {
    /** Never has a directory in it. */
    String name();

    long size();

    byte[] read() throws IOException;
}
