package com.societix.platform.notification;

/**
 * Why a resident is being told something (SOC-33, PLT-15). The class decides whether a WhatsApp or SMS
 * message may wait for the end of the society's quiet hours. See docs/api/events.md.
 */
public enum MessageClass {
    /** Safety alerts. Never held. */
    EMERGENCY(false),
    /** The resident must act, for example approve a visitor at the gate. Never held. */
    ACTION_REQUIRED(false),
    /** Receipts, bills and confirmations. Held during quiet hours. */
    TRANSACTIONAL(true),
    /** Notices and general updates. Held during quiet hours. */
    COMMUNITY(true);

    private final boolean heldInQuietHours;

    MessageClass(boolean heldInQuietHours) {
        this.heldInQuietHours = heldInQuietHours;
    }

    public boolean heldInQuietHours() {
        return heldInQuietHours;
    }
}
