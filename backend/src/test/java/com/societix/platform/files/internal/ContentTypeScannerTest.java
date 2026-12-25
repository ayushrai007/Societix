package com.societix.platform.files.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.societix.platform.files.FilePurpose.ContentTypes;
import com.societix.platform.files.internal.FileScanner.Verdict;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class ContentTypeScannerTest {

    private final ContentTypeScanner scanner = new ContentTypeScanner();

    @Test
    void recognisesEveryAllowListedTypeFromItsBytes() throws IOException {
        assertClean(ContentTypes.PDF, "%PDF-1.7 body".getBytes(StandardCharsets.US_ASCII));
        assertClean(ContentTypes.JPEG, bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 16, 'J', 'F', 'I', 'F'));
        assertClean(ContentTypes.PNG, bytes(0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0));
        assertClean(ContentTypes.WEBP, bytes('R', 'I', 'F', 'F', 1, 2, 3, 4, 'W', 'E', 'B', 'P', 'V', 'P', '8'));
        assertClean(ContentTypes.XLSX, zip("[Content_Types].xml", "xl/workbook.xml"));
        assertClean(ContentTypes.CSV, "unit,amount\nB-204,6400\nनाम,१\n".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void rejectsAFileWhoseBytesAreAnotherAllowedType() throws IOException {
        Verdict verdict = scan(ContentTypes.PNG, "%PDF-1.7".getBytes(StandardCharsets.US_ASCII));

        assertThat(verdict.clean()).isFalse();
        assertThat(verdict.rejection()).isEqualTo(ContentTypeScanner.TYPE_MISMATCH);
        assertThat(verdict.sniffedType()).isEqualTo(ContentTypes.PDF);
    }

    @Test
    void rejectsContentThatIsNotOnTheAllowList() throws IOException {
        assertUnrecognised(ContentTypes.PNG, "#!/bin/sh\necho hi\n".getBytes(StandardCharsets.US_ASCII));
        assertUnrecognised(ContentTypes.PDF, bytes('M', 'Z', 0x90, 0, 3, 0, 0, 0));
        assertUnrecognised(ContentTypes.JPEG, "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.US_ASCII));
        assertUnrecognised(ContentTypes.XLSX, zip("word/document.xml"));
        assertUnrecognised(ContentTypes.XLSX, zip("payload.exe"));
        assertUnrecognised(ContentTypes.WEBP, bytes('R', 'I', 'F', 'F', 1, 2, 3, 4, 'W', 'A', 'V', 'E'));
        assertUnrecognised(ContentTypes.PNG, new byte[0]);
    }

    @Test
    void acceptsCsvOnlyWhenDeclaredAndOnlyAsPlainText() throws IOException {
        byte[] text = "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8);

        assertUnrecognised(ContentTypes.PDF, text);
        assertUnrecognised(ContentTypes.CSV, bytes('a', ',', 'b', 0, 1, 2));
        assertUnrecognised(ContentTypes.CSV, bytes('a', 0xC3, 0x28));
    }

    @Test
    void workbookInflationBudgetCountsEveryEntryEvenAfterTheWorkbook() throws IOException {
        for (String first : new String[] {"xl/workbook.xml", "xl/sharedStrings.xml"}) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry(first));
                zip.write(new byte[4096]);
                zip.putNextEntry(new ZipEntry(first.equals("xl/workbook.xml") ? "xl/sheet.xml" : "xl/workbook.xml"));
                zip.write(new byte[4096]);
            }
            byte[] archive = bytes.toByteArray();
            assertThat(archive.length).isLessThan(4096);
            FileScanner.Content content = () -> new ByteArrayInputStream(archive);
            assertThat(new ContentTypeScanner(8192).scan(content, ContentTypes.XLSX).clean()).isTrue();
            for (int limit : new int[] {8191, 1024}) {
                assertThat(new ContentTypeScanner(limit).scan(content, ContentTypes.XLSX).rejection())
                        .isEqualTo(ContentTypeScanner.UNRECOGNISED_CONTENT);
            }
            assertUnrecognised(ContentTypes.PNG, archive);
        }
    }

    private void assertClean(String type, byte[] content) throws IOException {
        Verdict verdict = scan(type, content);
        assertThat(verdict.clean()).as(type).isTrue();
        assertThat(verdict.sniffedType()).isEqualTo(type);
    }

    private void assertUnrecognised(String declaredType, byte[] content) throws IOException {
        assertThat(scan(declaredType, content).rejection()).isEqualTo(ContentTypeScanner.UNRECOGNISED_CONTENT);
    }

    private Verdict scan(String declaredType, byte[] content) throws IOException {
        return scanner.scan(() -> new ByteArrayInputStream(content), declaredType);
    }

    private static byte[] zip(String... entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (String entry : entries) {
                zip.putNextEntry(new ZipEntry(entry));
                zip.write('x');
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] bytes(int... values) {
        byte[] bytes = new byte[values.length];
        for (int index = 0; index < values.length; index++) {
            bytes[index] = (byte) values[index];
        }
        return bytes;
    }
}
