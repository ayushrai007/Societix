package com.societix.governance.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * A society's confirmed minimum notice period for general meetings. There is no default: a Secretary
 * must set and confirm it against the society's state act and bylaws before any meeting can be
 * scheduled or any notice issued.
 */
public record NoticePolicy(int minimumNoticeDays, UUID confirmedBy, Instant confirmedAt) {}
