package com.societix.platform.files.internal;

/** PENDING_UPLOAD -> SCANNING -> AVAILABLE or REJECTED; any of them -> DELETED by the retention job. */
enum FileStatus {
    PENDING_UPLOAD,
    SCANNING,
    AVAILABLE,
    REJECTED,
    DELETED
}
