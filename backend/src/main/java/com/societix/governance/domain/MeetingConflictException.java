package com.societix.governance.domain;

/** The request conflicts with stored meeting state, such as a reused idempotency key (409). */
public class MeetingConflictException extends RuntimeException {

    public MeetingConflictException(String message) {
        super(message);
    }
}
