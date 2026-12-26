package com.societix.migration.source;

import java.util.ArrayList;
import java.util.List;

/** Collects read errors up to a cap, then counts the rest in one closing error. */
final class ErrorList {

    private final int max;
    private final List<ReadError> errors = new ArrayList<>();
    private long dropped;

    ErrorList(int max) {
        this.max = max;
    }

    void add(String location, String message) {
        if (errors.size() < max) {
            errors.add(new ReadError(location, message));
        } else {
            dropped++;
        }
    }

    /** Every error added, listed or not. */
    long size() {
        return errors.size() + dropped;
    }

    List<ReadError> toList() {
        List<ReadError> all = new ArrayList<>(errors);
        if (dropped > 0) {
            all.add(new ReadError("file", dropped + " further errors were not listed"));
        }
        return all;
    }
}
