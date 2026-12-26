package com.societix.platform.reports;

import com.societix.platform.files.FilePurpose.ContentTypes;

/** The file formats a report run can produce. */
public enum ReportFormat {
    CSV(ContentTypes.CSV),
    XLSX(ContentTypes.XLSX);

    private final String contentType;

    ReportFormat(String contentType) {
        this.contentType = contentType;
    }

    public String contentType() {
        return contentType;
    }
}
