package com.societix.gate.internal;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * A passcode entry refused because the passcode was wrong. {@link WorkerPasscodeThrottle} counts
 * these, and only these and a failed device check, as failed attempts.
 */
public class PasscodeRejectedException extends ResponseStatusException {

    PasscodeRejectedException(HttpStatus status, String reason) {
        super(status, reason);
    }
}
