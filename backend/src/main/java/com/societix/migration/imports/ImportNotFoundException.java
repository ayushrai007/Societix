package com.societix.migration.imports;

/** The job does not exist or belongs to another society. */
public class ImportNotFoundException extends RuntimeException {

    public ImportNotFoundException() {
        super("The import job was not found");
    }
}
