package com.societix.platform.notification;

/** A channel failure whose remote delivery outcome may be ambiguous. */
public class NotificationDeliveryException extends RuntimeException {

    private final boolean outcomeUnknown;

    public NotificationDeliveryException(String message, boolean outcomeUnknown) {
        super(message);
        this.outcomeUnknown = outcomeUnknown;
    }

    public boolean outcomeUnknown() {
        return outcomeUnknown;
    }
}
