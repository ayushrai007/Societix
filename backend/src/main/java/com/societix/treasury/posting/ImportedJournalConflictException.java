package com.societix.treasury.posting;

/** An imported journal cannot be posted: its key was posted with other content, or its date is not open. */
public class ImportedJournalConflictException extends RuntimeException {

    public ImportedJournalConflictException(String message) {
        super(message);
    }
}
