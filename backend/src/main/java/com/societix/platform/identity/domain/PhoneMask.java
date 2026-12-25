package com.societix.platform.identity.domain;

/** Masks a phone number for lists, keeping the plus sign and the last four digits (SOC-142). */
public final class PhoneMask {

    private PhoneMask() {}

    public static String mask(String phoneNumber) {
        if (phoneNumber == null || phoneNumber.length() <= 4) {
            return phoneNumber == null ? null : "****";
        }
        int keep = phoneNumber.length() - 4;
        StringBuilder masked = new StringBuilder(phoneNumber.length());
        for (int i = 0; i < phoneNumber.length(); i++) {
            char c = phoneNumber.charAt(i);
            masked.append(i < keep && Character.isDigit(c) ? '*' : c);
        }
        return masked.toString();
    }
}
