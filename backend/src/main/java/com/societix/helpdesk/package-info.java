/**
 * Resident and committee tickets (review item HD-01): complaints and requests are daily resident work,
 * not a governance record. Other modules read open tickets only through the {@code open-tickets} named
 * interface; the committee handover pack is one such reader.
 */
@org.springframework.modulith.ApplicationModule(displayName = "Helpdesk")
package com.societix.helpdesk;
