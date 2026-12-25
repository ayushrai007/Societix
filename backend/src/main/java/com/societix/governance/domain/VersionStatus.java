package com.societix.governance.domain;

/** Where a document version stands on a given society-local day (SOC-165). */
public enum VersionStatus {
    /** Takes effect after that day. */
    UPCOMING,
    /** The newest version whose effective date has been reached. */
    IN_FORCE,
    /** A later version has taken effect. */
    SUPERSEDED
}
