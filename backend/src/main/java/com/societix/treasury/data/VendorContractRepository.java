package com.societix.treasury.data;

import com.societix.treasury.domain.RenewalType;
import com.societix.treasury.domain.VendorContract;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Vendor contracts with the vendor payouts (SOC-106) recorded against them. */
@Repository
public class VendorContractRepository {

    /**
     * A contract with its payout link: the contract vendor's executed payouts and payouts still in
     * flight, both dated inside the contract's covered period.
     */
    private static final String SELECT_WITH_PAYOUTS = """
            SELECT c.id, c.tenant_id, c.vendor_id, c.vendor_reference, c.vendor_name, c.scope, c.contract_value_minor,
                   c.starts_on, c.ends_on, c.renewal_type, c.renewal_notice_days, c.document_reference,
                   c.status, c.terminated_on, c.created_by_membership_id, c.created_at, c.version,
                   coalesce(p.executed_net_minor, 0) AS executed_net_minor,
                   coalesce(p.executed_count, 0) AS executed_count,
                   coalesce(p.pending_count, 0) AS pending_count
            FROM vendor_contract c
            LEFT JOIN LATERAL (
                SELECT sum(vp.net_amount_minor) FILTER (WHERE vp.status = 'EXECUTED') AS executed_net_minor,
                       count(*) FILTER (WHERE vp.status = 'EXECUTED') AS executed_count,
                       count(*) FILTER (WHERE vp.status IN ('REQUESTED', 'APPROVED', 'SUBMITTED'))
                           AS pending_count
                FROM vendor_payout vp
                WHERE vp.tenant_id = c.tenant_id AND vp.vendor_id = c.vendor_id
                  -- Executed and pending payouts alike count only inside the contract's covered period,
                  -- so two contracts with the same vendor never share a payout.
                  AND vp.payout_date >= c.starts_on
                  AND vp.payout_date <= coalesce(c.terminated_on, c.ends_on, vp.payout_date)
            ) p ON true
            """;

    private final JdbcTemplate jdbcTemplate;

    public VendorContractRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(VendorContract contract) {
        jdbcTemplate.update(
                """
                INSERT INTO vendor_contract(
                    id, tenant_id, vendor_id, vendor_reference, vendor_name, scope, contract_value_minor,
                    starts_on, ends_on, renewal_type, renewal_notice_days, document_reference,
                    created_by_membership_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                contract.id(),
                contract.tenantId(),
                contract.vendorId(),
                contract.vendorReference(),
                contract.vendorName(),
                contract.scope(),
                contract.contractValueMinor(),
                contract.startsOn(),
                contract.endsOn(),
                contract.renewalType().name(),
                contract.renewalNoticeDays(),
                contract.documentReference(),
                contract.createdByMembershipId(),
                Timestamp.from(contract.createdAt()));
    }

    public Optional<VendorContract> find(UUID contractId) {
        return jdbcTemplate.query(SELECT_WITH_PAYOUTS + " WHERE c.id = ?", this::map, contractId).stream()
                .findFirst();
    }

    public boolean lock(UUID contractId) {
        return !jdbcTemplate.queryForList("SELECT id FROM vendor_contract WHERE id = ? FOR UPDATE", UUID.class, contractId)
                .isEmpty();
    }

    /** One page in start-date order; fetches one extra row so the caller can tell if more exist. */
    public List<VendorContract> page(int page, int size) {
        return jdbcTemplate.query(
                SELECT_WITH_PAYOUTS + " ORDER BY c.starts_on, c.id LIMIT ? OFFSET ?",
                this::map,
                size + 1,
                (long) page * size);
    }

    /** Every contract that has not been terminated, for the committee handover pack. */
    public List<VendorContract> notTerminated() {
        return jdbcTemplate.query(
                SELECT_WITH_PAYOUTS + " WHERE c.status = 'ACTIVE' ORDER BY c.starts_on, c.id", this::map);
    }

    public int terminate(UUID contractId, LocalDate terminatedOn) {
        return jdbcTemplate.update(
                "UPDATE vendor_contract SET status = 'TERMINATED', terminated_on = ? WHERE id = ? AND status = 'ACTIVE'",
                terminatedOn,
                contractId);
    }

    private VendorContract map(ResultSet rs, int rowNumber) throws SQLException {
        return new VendorContract(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("vendor_id", UUID.class),
                rs.getString("vendor_reference"),
                rs.getString("vendor_name"),
                rs.getString("scope"),
                rs.getLong("contract_value_minor"),
                rs.getObject("starts_on", LocalDate.class),
                rs.getObject("ends_on", LocalDate.class),
                RenewalType.valueOf(rs.getString("renewal_type")),
                rs.getObject("renewal_notice_days", Integer.class),
                rs.getString("document_reference"),
                "TERMINATED".equals(rs.getString("status")),
                rs.getObject("terminated_on", LocalDate.class),
                rs.getObject("created_by_membership_id", UUID.class),
                rs.getTimestamp("created_at").toInstant(),
                new VendorContract.PayoutLink(
                        rs.getLong("executed_net_minor"), rs.getInt("executed_count"), rs.getInt("pending_count")),
                rs.getLong("version"));
    }

    /**
     * Claims every renewal reminder of the current society that is due on {@code today}: active
     * contracts whose reminder date has come and whose end date has not passed, each claimed once per
     * reminder date. Returns the claimed contract ids; a repeated or concurrent claim returns none.
     */
    public List<UUID> claimDueRenewalReminders(java.time.LocalDate today) {
        return jdbcTemplate.queryForList(
                """
                INSERT INTO vendor_contract_renewal_reminder (tenant_id, contract_id, reminder_on)
                SELECT tenant_id, id, renewal_reminder_on FROM vendor_contract
                WHERE status = 'ACTIVE' AND renewal_reminder_on <= ? AND ends_on >= ?
                ON CONFLICT DO NOTHING
                RETURNING contract_id
                """,
                UUID.class,
                today,
                today);
    }
}
