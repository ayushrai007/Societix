/**
 * Membership facts and committee access changes that other modules may use.
 *
 * <p>Everything here runs inside the caller's transaction, under the society bound for row-level
 * security, so a governance or treasury use case can combine it with its own writes atomically.
 */
@org.springframework.modulith.NamedInterface("membership-access")
package com.societix.platform.identity.access;
