package com.societix.gate.internal;

import java.time.Duration;

/** Too many wrong worker passcodes from one guard, one tablet or one society; answered as 429. */
public class TooManyPasscodeAttemptsException extends RuntimeException {

    private final Duration retryAfter;

    TooManyPasscodeAttemptsException(Duration retryAfter) {
        super("Too many wrong passcodes. Try again later");
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
