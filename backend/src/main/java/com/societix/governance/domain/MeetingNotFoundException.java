package com.societix.governance.domain;

/** The meeting does not exist in the request's society (404). Other societies' meetings look absent. */
public class MeetingNotFoundException extends RuntimeException {

    public MeetingNotFoundException(String message) {
        super(message);
    }
}
