package com.societix.migration.imports;

import com.societix.platform.error.ProblemCode;

/** A {@code 409}: the job's state, its maker, its file or its content does not allow the command. */
public class ImportConflictException extends RuntimeException {

    private final ProblemCode code;

    public ImportConflictException(ProblemCode code, String message) {
        super(message);
        this.code = code;
    }

    public ProblemCode code() {
        return code;
    }
}
