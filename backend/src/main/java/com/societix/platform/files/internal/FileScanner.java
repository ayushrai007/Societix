package com.societix.platform.files.internal;

import java.io.IOException;
import java.io.InputStream;

/** Decides whether an uploaded file may become available. An antivirus engine implements this later. */
interface FileScanner {

    Verdict scan(Content content, String declaredType) throws IOException;

    /** Reopens the uploaded bytes from the start each time. */
    @FunctionalInterface
    interface Content {
        InputStream open() throws IOException;
    }

    /**
     * @param sniffedType the type the bytes actually are, or null when it is not on the allow-list
     * @param rejection null for a clean file, otherwise the reason code stored on the file
     */
    record Verdict(String sniffedType, String rejection) {
        boolean clean() {
            return rejection == null;
        }
    }
}
