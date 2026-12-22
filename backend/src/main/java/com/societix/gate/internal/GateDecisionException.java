package com.societix.gate.internal;

public final class GateDecisionException extends RuntimeException {

    public enum Reason { NOT_FOUND, ALREADY_DECIDED }

    private final Reason reason;

    public GateDecisionException(Reason reason) {
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
