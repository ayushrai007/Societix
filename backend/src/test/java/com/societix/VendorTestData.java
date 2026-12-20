package com.societix;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Inserts a vendor with an approved, current bank account (SOC-112) for tests that need payouts.
 * Call it inside a transaction that has set {@code app.tenant_id} to {@code tenantId}.
 */
final class VendorTestData {

    private VendorTestData() {}

    static UUID vendorWithBankAccount(JdbcTemplate jdbc, UUID tenantId, String displayName) {
        UUID proposer = account(jdbc);
        UUID approver = account(jdbc);
        UUID vendorId = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO vendor (id, tenant_id, legal_name, display_name, category, created_by, idempotency_key)
                VALUES (?, ?, ?, ?, 'HOUSEKEEPING', ?, ?)
                """,
                vendorId,
                tenantId,
                displayName + " Private Limited",
                displayName,
                proposer,
                "test-vendor-" + vendorId);
        jdbc.update(
                """
                INSERT INTO vendor_bank_revision (id, tenant_id, vendor_id, account_last4, account_enc, ifsc,
                    beneficiary_name, status, proposed_by, proposed_at, approved_by, approved_at, valid_during,
                    idempotency_key)
                VALUES (?, ?, ?, '1234', ?, 'HDFC0001234', ?, 'APPROVED', ?, now() - interval '1 minute', ?,
                    now() - interval '30 seconds', tstzrange(now() - interval '30 seconds', NULL, '[)'), ?)
                """,
                UUID.randomUUID(),
                tenantId,
                vendorId,
                new byte[32],
                displayName,
                proposer,
                approver,
                "test-bank-" + vendorId);
        return vendorId;
    }

    private static UUID account(JdbcTemplate jdbc) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO identity_account (id, firebase_uid, phone_number_cipher) VALUES (?, ?, ?)",
                id,
                "vendor-test-" + id,
                new byte[] {1});
        return id;
    }
}
