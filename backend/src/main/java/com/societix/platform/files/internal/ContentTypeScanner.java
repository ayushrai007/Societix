package com.societix.platform.files.internal;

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

    @Override
    public Verdict scan(Content content, String declaredType) throws IOException {
        String sniffed = sniff(content, declaredType);
        if (sniffed == null) {
            return new Verdict(null, UNRECOGNISED_CONTENT);
        }
        return new Verdict(sniffed, sniffed.equals(declaredType) ? null : TYPE_MISMATCH);
    }

    private static String sniff(Content content, String declaredType) throws IOException {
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
            return isWorkbook(content) ? ContentTypes.XLSX : null;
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

    /** Reads entry names only, never entry content, so a compressed bomb is not expanded. */
    private static boolean isWorkbook(Content content) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(content.open())) {
            ZipEntry entry;
            for (int count = 0; count < MAX_ZIP_ENTRIES && (entry = zip.getNextEntry()) != null; count++) {
                if ("xl/workbook.xml".equals(entry.getName())) {
                    return true;
                }
            }
            return false;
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
