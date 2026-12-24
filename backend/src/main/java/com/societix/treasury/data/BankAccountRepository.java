package com.societix.treasury.data;

import com.societix.treasury.domain.BankAccount;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Society bank accounts and their signatory history. */
@Repository
public class BankAccountRepository {

    private final JdbcTemplate jdbcTemplate;

    public BankAccountRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** Inserts the account, or returns false if the society already has an account with this label. */
    public boolean insert(BankAccount account) {
        return jdbcTemplate.update(
                        """
                        INSERT INTO bank_account(
                            id, tenant_id, account_label, bank_name, ifsc, account_number_last4,
                            created_by_membership_id, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, account_label) DO NOTHING
                        """,
                        account.id(),
                        account.tenantId(),
                        account.accountLabel(),
                        account.bankName(),
                        account.ifsc(),
                        account.accountNumberLast4(),
                        account.createdByMembershipId(),
                        Timestamp.from(account.createdAt()))
                == 1;
    }

    /**
     * Serializes signatory changes to one account for the rest of the transaction. The runtime role
     * cannot update bank accounts, so a transaction-scoped advisory lock stands in for a row lock.
     */
    public boolean lock(UUID accountId) {
        if (!exists(accountId)) {
            return false;
        }
        jdbcTemplate.queryForList(
                "SELECT true FROM (SELECT pg_advisory_xact_lock(hashtextextended(?, 0))) AS locked",
                Boolean.class,
                "bank_account:" + accountId);
        return true;
    }

    public boolean exists(UUID accountId) {
        Integer count = jdbcTemplate.queryForObject("SELECT count(*) FROM bank_account WHERE id = ?", Integer.class, accountId);
        return count != null && count == 1;
    }

    public Optional<BankAccount> find(UUID accountId) {
        return withSignatories(jdbcTemplate.query(ACCOUNT_SELECT + " WHERE id = ?", this::mapAccount, accountId))
                .stream()
                .findFirst();
    }

    /** One page in label order; fetches one extra row so the caller can tell if more exist. */
    public List<BankAccount> page(int page, int size) {
        return withSignatories(jdbcTemplate.query(
                ACCOUNT_SELECT + " ORDER BY account_label, id LIMIT ? OFFSET ?",
                this::mapAccount,
                size + 1,
                (long) page * size));
    }

    public List<BankAccount> all() {
        return withSignatories(jdbcTemplate.query(ACCOUNT_SELECT + " ORDER BY account_label, id", this::mapAccount));
    }

    public LocalDate latestSignatoryStart(UUID accountId) {
        return jdbcTemplate.queryForObject(
                "SELECT max(effective_from) FROM bank_signatory WHERE bank_account_id = ?", LocalDate.class, accountId);
    }

    public List<UUID> signatoriesInEffectOn(UUID accountId, LocalDate date) {
        return jdbcTemplate.queryForList(
                """
                SELECT membership_id FROM bank_signatory
                WHERE bank_account_id = ? AND effective_from <= ?
                  AND (effective_to IS NULL OR ? < effective_to)
                ORDER BY membership_id
                """,
                UUID.class,
                accountId,
                date,
                date);
    }

    public void addSignatory(
            UUID tenantId, UUID accountId, UUID membershipId, LocalDate effectiveFrom, String changeReference) {
        jdbcTemplate.update(
                """
                INSERT INTO bank_signatory(id, tenant_id, bank_account_id, membership_id, effective_from, change_reference)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(),
                tenantId,
                accountId,
                membershipId,
                effectiveFrom,
                changeReference);
    }

    public int endSignatory(UUID accountId, UUID membershipId, LocalDate effectiveTo, String endedReference) {
        return jdbcTemplate.update(
                """
                UPDATE bank_signatory SET effective_to = ?, ended_reference = ?
                WHERE bank_account_id = ? AND membership_id = ? AND effective_from <= ?
                  AND (effective_to IS NULL OR ? < effective_to)
                """,
                effectiveTo,
                endedReference,
                accountId,
                membershipId,
                effectiveTo,
                effectiveTo);
    }

    private static final String ACCOUNT_SELECT = """
            SELECT id, tenant_id, account_label, bank_name, ifsc, account_number_last4,
                   created_by_membership_id, created_at, version
            FROM bank_account
            """;

    /** Adds each account's signatory history; accounts per call are bounded by the page size. */
    private List<BankAccount> withSignatories(List<BankAccount> accounts) {
        return accounts.stream()
                .map(account -> new BankAccount(
                        account.id(),
                        account.tenantId(),
                        account.accountLabel(),
                        account.bankName(),
                        account.ifsc(),
                        account.accountNumberLast4(),
                        account.createdByMembershipId(),
                        account.createdAt(),
                        jdbcTemplate.query(
                                """
                                SELECT membership_id, effective_from, effective_to, change_reference, ended_reference
                                FROM bank_signatory
                                WHERE bank_account_id = ?
                                ORDER BY effective_from, membership_id, created_at
                                """,
                                (rs, rowNumber) -> new BankAccount.Signatory(
                                        rs.getObject("membership_id", UUID.class),
                                        rs.getObject("effective_from", LocalDate.class),
                                        rs.getObject("effective_to", LocalDate.class),
                                        rs.getString("change_reference"),
                                        rs.getString("ended_reference")),
                                account.id()),
                        account.version()))
                .toList();
    }

    private BankAccount mapAccount(ResultSet rs, int rowNumber) throws SQLException {
        return new BankAccount(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("account_label"),
                rs.getString("bank_name"),
                rs.getString("ifsc"),
                rs.getString("account_number_last4"),
                rs.getObject("created_by_membership_id", UUID.class),
                rs.getTimestamp("created_at").toInstant(),
                List.of(),
                rs.getLong("version"));
    }

    /** Advances the account's version for a signatory change; the trigger adds 1 to it. */
    public void advanceVersion(UUID accountId) {
        jdbcTemplate.update("UPDATE bank_account SET version = version WHERE id = ?", accountId);
    }
}
