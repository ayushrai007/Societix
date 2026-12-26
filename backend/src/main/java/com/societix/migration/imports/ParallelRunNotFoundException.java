package com.societix.migration.imports;

/** The parallel run or comparison does not exist or belongs to another society. */
class ParallelRunNotFoundException extends RuntimeException {

    ParallelRunNotFoundException() {
        super("The parallel run was not found");
    }
}
