package com.societix.platform.identity.access;

/** A membership given to {@link MembershipAccess} cannot take part in the requested change. */
public class MembershipAccessException extends RuntimeException {

    public MembershipAccessException(String message) {
        super(message);
    }
}
