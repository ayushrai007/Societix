package com.societix.copilot.domain;

/** Why a copilot query was refused. Each value is stored in {@code copilot_query_log.refusal}. */
public enum QueryRefusal {
    /** The body is not a JSON object. */
    MALFORMED_REQUEST,
    /** The body has a field other than {@code template} and {@code parameters}, such as {@code sql}. */
    UNKNOWN_FIELD,
    /** No template has exactly this name. */
    UNKNOWN_TEMPLATE,
    /** A parameter the template does not take. */
    UNKNOWN_PARAMETER,
    /** A required parameter is absent. */
    MISSING_PARAMETER,
    /** A parameter value is not a value of its type, or the dates are reversed. */
    INVALID_PARAMETER,
    /** None of the caller's roles may run the template. */
    ROLE_NOT_ALLOWED
}
