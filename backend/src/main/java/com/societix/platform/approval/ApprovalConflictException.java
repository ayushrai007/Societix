package com.societix.platform.approval;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** A decision that the round's state or the maker-checker rule refuses: {@code 409}. */
public class ApprovalConflictException extends ResponseStatusException {

    public ApprovalConflictException(String reason) {
        super(HttpStatus.CONFLICT, reason);
    }
}
