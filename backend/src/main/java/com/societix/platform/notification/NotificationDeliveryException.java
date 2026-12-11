package com.societix.platform.notification;

/** A channel failure whose remote delivery outcome may be ambiguous. */
public class NotificationDeliveryException extends RuntimeException {

    private final boolean outcomeUnknown;
    private final boolean retryable;

    public NotificationDeliveryException(String message, boolean outcomeUnknown) {
        this(message, outcomeUnknown, false);
    }

    public NotificationDeliveryException(String message, boolean outcomeUnknown, boolean retryable) {
        super(message);
        this.outcomeUnknown = outcomeUnknown;
        this.retryable = !outcomeUnknown && retryable;
    }

    public boolean retryable() {
        return retryable;
    }

    public boolean outcomeUnknown() {
        return outcomeUnknown;
    }
}
