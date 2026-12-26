package com.societix.platform.files;

import java.util.Set;

/** What a file is for. The purpose fixes its allowed content types, size limit and retention class. */
public enum FilePurpose {
    TICKET_PHOTO(RetentionClass.OPERATIONAL, 10, true, ContentTypes.JPEG, ContentTypes.PNG, ContentTypes.WEBP),
    DOCUMENT(RetentionClass.PERMANENT, 25, true,
            ContentTypes.PDF, ContentTypes.JPEG, ContentTypes.PNG, ContentTypes.CSV, ContentTypes.XLSX),
    CONTRACT(RetentionClass.FINANCIAL, 25, true, ContentTypes.PDF, ContentTypes.JPEG, ContentTypes.PNG),
    /** Rendered by Societix when a bill is posted (SOC-101); a client cannot upload one. */
    BILL_PDF(RetentionClass.FINANCIAL, 5, false, ContentTypes.PDF),
    RECEIPT_PROOF(RetentionClass.FINANCIAL, 10, true,
            ContentTypes.PDF, ContentTypes.JPEG, ContentTypes.PNG, ContentTypes.WEBP),
    /** Written by a report run (SOC-25); a client cannot upload one. */
    REPORT_EXPORT(RetentionClass.TRANSIENT, 50, false, ContentTypes.CSV, ContentTypes.PDF, ContentTypes.XLSX),
    MOVE_DOCUMENT(RetentionClass.OPERATIONAL, 10, true, ContentTypes.PDF, ContentTypes.JPEG, ContentTypes.PNG);

    private static final long MEBIBYTE = 1024L * 1024L;

    /** Maximum total size of an XLSX workbook's expanded ZIP entries. */
    public static final long MAX_XLSX_INFLATED_BYTES = 4 * DOCUMENT.maxBytes();

    private final RetentionClass retentionClass;
    private final long maxBytes;
    private final boolean clientUpload;
    private final Set<String> contentTypes;

    FilePurpose(RetentionClass retentionClass, int maxMebibytes, boolean clientUpload, String... contentTypes) {
        this.retentionClass = retentionClass;
        this.maxBytes = maxMebibytes * MEBIBYTE;
        this.clientUpload = clientUpload;
        this.contentTypes = Set.of(contentTypes);
    }

    public RetentionClass retentionClass() {
        return retentionClass;
    }

    public long maxBytes() {
        return maxBytes;
    }

    /** Whether {@code POST /api/v1/uploads} accepts this purpose. */
    public boolean clientUpload() {
        return clientUpload;
    }

    public boolean allows(String contentType) {
        return contentTypes.contains(contentType);
    }

    /** The complete allow-list of content types; nothing outside it is ever stored. */
    public static final class ContentTypes {
        public static final String PDF = "application/pdf";
        public static final String JPEG = "image/jpeg";
        public static final String PNG = "image/png";
        public static final String WEBP = "image/webp";
        public static final String CSV = "text/csv";
        public static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

        private ContentTypes() {}
    }
}
