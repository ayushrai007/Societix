package com.societix.platform.notification.internal;

import com.societix.platform.identity.domain.PhoneNumberProtector;
import com.societix.platform.notification.ResidentContactResolver;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Resolves verified phone data from an approved resident membership under PostgreSQL RLS. */
@Component
public class MembershipResidentContactResolver implements ResidentContactResolver {

    private final JdbcTemplate jdbcTemplate;
    private final PhoneNumberProtector phoneNumberProtector;

    public MembershipResidentContactResolver(JdbcTemplate jdbcTemplate, PhoneNumberProtector phoneNumberProtector) {
        this.jdbcTemplate = jdbcTemplate;
        this.phoneNumberProtector = phoneNumberProtector;
    }

    /**
     * The {@code residentId} is SOC-11's identity ID (the JWT {@code userId} claim). The caller
     * must already be in the outbox processor's transaction with {@code app.tenant_id} bound to
     * {@code societyId}.
     * A lookup rejection does not mark that transaction rollback-only, so the handler can
     * record a failed attempt or fall back to another channel.
     */
    @Override
    @Transactional(readOnly = true, propagation = Propagation.MANDATORY,
            noRollbackFor = {IllegalStateException.class, IllegalArgumentException.class})
    public String resolveWhatsAppNumber(UUID societyId, UUID residentId) {
        UUID activeTenant = activeTenant();
        if (!activeTenant.equals(societyId)) {
            throw new IllegalStateException("Resident contact lookup tenant does not match the active transaction");
        }

        List<byte[]> encryptedPhones = jdbcTemplate.query(
                """
                SELECT identity.phone_number_cipher
                FROM society_membership membership
                JOIN identity_account identity ON identity.id = membership.identity_id
                WHERE membership.tenant_id = ?
                  AND membership.identity_id = ?
                  AND membership.membership_type = 'RESIDENT'
                  AND membership.status = 'APPROVED'
                """,
                (resultSet, rowNumber) -> resultSet.getBytes("phone_number_cipher"),
                societyId,
                residentId);
        if (encryptedPhones.isEmpty()) {
            throw new IllegalStateException("Approved resident WhatsApp contact was not found");
        }
        return phoneNumberProtector.decrypt(encryptedPhones.getFirst());
    }

    private UUID activeTenant() {
        String tenant = jdbcTemplate.queryForObject(
                "select coalesce(current_setting('app.tenant_id', true), '')", String.class);
        try {
            return UUID.fromString(tenant);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("Resident contact lookup requires a valid tenant context");
        }
    }
}
