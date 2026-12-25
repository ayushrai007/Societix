package com.societix.platform.files.internal;

import com.societix.platform.files.FilePurpose;
import com.societix.platform.files.FilePurpose.ContentTypes;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.springframework.stereotype.Component;

/**
 * The first scanner: it reads what a file really is from its leading bytes and rejects anything that
 * is not the allow-listed type the uploader declared. It stops a script or executable renamed as an
 * image; it is not an antivirus engine and detects no malware inside a valid file.
 */
@Component
class ContentTypeScanner implements FileScanner {

    static final String TYPE_MISMATCH = "TYPE_MISMATCH";
    static final String UNRECOGNISED_CONTENT = "UNRECOGNISED_CONTENT";

    private static final int HEADER_BYTES = 12;
    private static final int MAX_ZIP_ENTRIES = 2000;

    private final long maxInflatedBytes;

    ContentTypeScanner() {
        // DOCUMENT is the only client upload purpose that accepts XLSX.
        this(4 * FilePurpose.DOCUMENT.maxBytes());
    }

    ContentTypeScanner(long maxInflatedBytes) {
        this.maxInflatedBytes = maxInflatedBytes;
    }

    @Override
    public Verdict scan(Content content, String declaredType) throws IOException {
        String sniffed = sniff(content, declaredType);
        if (sniffed == null) {
            return new Verdict(null, UNRECOGNISED_CONTENT);
        }
        return new Verdict(sniffed, sniffed.equals(declaredType) ? null : TYPE_MISMATCH);
    }

    private String sniff(Content content, String declaredType) throws IOException {
        byte[] header;
        try (InputStream input = content.open()) {
            header = input.readNBytes(HEADER_BYTES);
        }
        if (startsWith(header, '%', 'P', 'D', 'F', '-')) {
            return ContentTypes.PDF;
        }
        if (startsWith(header, 0xFF, 0xD8, 0xFF)) {
            return ContentTypes.JPEG;
        }
        if (startsWith(header, 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A)) {
            return ContentTypes.PNG;
        }
        if (startsWith(header, 'R', 'I', 'F', 'F') && header.length == HEADER_BYTES
                && startsWith(Arrays.copyOfRange(header, 8, 12), 'W', 'E', 'B', 'P')) {
            return ContentTypes.WEBP;
        }
        if (startsWith(header, 'P', 'K', 0x03, 0x04)) {
            return ContentTypes.XLSX.equals(declaredType) && isWorkbook(content, maxInflatedBytes)
                    ? ContentTypes.XLSX : null;
        }
        // CSV has no signature, so it is accepted only when declared and only as plain UTF-8 text.
        return ContentTypes.CSV.equals(declaredType) && isPlainText(content) ? ContentTypes.CSV : null;
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int index = 0; index < prefix.length; index++) {
            if ((bytes[index] & 0xFF) != prefix[index]) {
                return false;
            }
        }
        return true;
    }

    /** getNextEntry() drains unfinished entries. Count the actual bytes across the entire archive,
     * including the workbook and any later entries, before advancing to the next header. */
    private static boolean isWorkbook(Content content, long remaining) {
        try (ZipInputStream zip = new ZipInputStream(content.open())) {
            byte[] buffer = new byte[8192];
            boolean workbook = false;
            int count = 0;
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++count > MAX_ZIP_ENTRIES) {
                    return false;
                }
                workbook |= "xl/workbook.xml".equals(entry.getName());
                int read;
                while ((read = zip.read(buffer, 0, (int) Math.min(buffer.length, remaining + 1))) != -1) {
                    remaining -= read;
                    if (remaining < 0) {
                        return false;
                    }
                }
            }
            return workbook;
        } catch (IOException | IllegalArgumentException _) {
            return false;
        }
    }

    private static boolean isPlainText(Content content) throws IOException {
        var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try (Reader reader = new InputStreamReader(content.open(), decoder)) {
            char[] buffer = new char[8192];
            for (int read; (read = reader.read(buffer)) != -1; ) {
                for (int index = 0; index < read; index++) {
                    char character = buffer[index];
                    if (character < 0x20 && character != '\t' && character != '\n' && character != '\r') {
                        return false;
                    }
                }
            }
            return true;
        } catch (CharacterCodingException _) {
            return false;
        }
    }
}
