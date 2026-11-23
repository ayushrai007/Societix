package com.societix.treasury.internal;

import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.treasury.data.PayoutLedgerRepository;
import com.societix.treasury.data.VendorPayoutRepository;
import com.societix.treasury.domain.PayoutConflictException;
import com.societix.treasury.domain.PayoutNotFoundException;
import com.societix.treasury.domain.PayoutRequestException;
import com.societix.treasury.domain.PayoutStatus;
import com.societix.treasury.domain.VendorPayout;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class PayoutService {

    private final JdbcTemplate jdbcTemplate;
    private final VendorPayoutRepository payouts;
    private final PayoutLedgerRepository ledger;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    public PayoutService(
            JdbcTemplate jdbcTemplate,
            VendorPayoutRepository payouts,
            PayoutLedgerRepository ledger,
            OutboxWriter outbox,
            JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.payouts = payouts;
        this.ledger = ledger;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    @Transactional
    public VendorPayout request(
            UUID tenantId,
            UUID makerId,
            String vendorReference,
            LocalDate payoutDate,
            long baseAmountMinor,
            long gstInputTaxMinor,
            long tdsWithheldMinor,
            String idempotencyKey) {
        setTenant(tenantId);
        String key = idempotencyKey(idempotencyKey);
        String reference = vendorReference.trim();
        var existing = payouts.findByIdempotencyKey(key);
        if (existing.isPresent()) {
            return matchingRequest(
                    existing.get(),
                    tenantId,
                    makerId,
                    reference,
                    payoutDate,
                    baseAmountMinor,
                    gstInputTaxMinor,
                    tdsWithheldMinor);
        }

        Instant now = Instant.now();
        VendorPayout payout;
        try {
            payout = VendorPayout.request(
                    UUID.randomUUID(),
                    tenantId,
                    reference,
                    payoutDate,
                    baseAmountMinor,
                    gstInputTaxMinor,
                    tdsWithheldMinor,
                    makerId,
                    key,
                    now);
        } catch (IllegalArgumentException exception) {
            throw new PayoutRequestException(exception.getMessage());
        }
        if (!payouts.insert(payout)) {
            VendorPayout concurrent = payouts.findByIdempotencyKey(key)
                    .orElseThrow(() -> new PayoutConflictException("The payout request could not be created"));
            return matchingRequest(
                    concurrent,
                    tenantId,
                    makerId,
                    reference,
                    payoutDate,
                    baseAmountMinor,
                    gstInputTaxMinor,
                    tdsWithheldMinor);
        }
        payouts.appendAction(payout, "REQUESTED", makerId, key, now);
        outbox.append(new OutboxEvent(tenantId, "treasury.payout.requested", event(payout)));
        return payout;
    }

    @Transactional
    public VendorPayout approve(UUID tenantId, UUID checkerId, UUID payoutId, String idempotencyKey) {
        setTenant(tenantId);
        String key = idempotencyKey(idempotencyKey);
        VendorPayout current = payouts.findForUpdate(payoutId).orElseThrow(PayoutNotFoundException::new);
        if (current.status() != PayoutStatus.REQUESTED) {
            if (checkerId.equals(current.checkerId())) {
                return current;
            }
            throw new PayoutConflictException("The payout was already approved by another checker");
        }

        Instant now = Instant.now();
        VendorPayout approved = current.approve(checkerId, now);
        payouts.saveApproval(approved);
        payouts.appendAction(approved, "APPROVED", checkerId, key, now);
        outbox.append(new OutboxEvent(tenantId, "treasury.payout.approved", event(approved)));
        return approved;
    }

    @Transactional
    public VendorPayout execute(UUID tenantId, UUID actorId, UUID payoutId, String idempotencyKey) {
        setTenant(tenantId);
        String key = idempotencyKey(idempotencyKey);
        VendorPayout current = payouts.findForUpdate(payoutId).orElseThrow(PayoutNotFoundException::new);
        if (current.status() == PayoutStatus.EXECUTED) {
            return current;
        }
        if (current.status() != PayoutStatus.APPROVED) {
            throw new PayoutConflictException("An unapproved payout cannot execute");
        }

        UUID transactionId = ledger.post(current, actorId);
        Instant now = Instant.now();
        VendorPayout executed = current.execute(transactionId, now);
        payouts.saveExecution(executed);
        payouts.appendAction(executed, "EXECUTED", actorId, key, now);
        outbox.append(new OutboxEvent(tenantId, "treasury.payout.executed", event(executed)));
        return executed;
    }

    private VendorPayout matchingRequest(
            VendorPayout existing,
            UUID tenantId,
            UUID makerId,
            String vendorReference,
            LocalDate payoutDate,
            long baseAmountMinor,
            long gstInputTaxMinor,
            long tdsWithheldMinor) {
        if (!existing.matchesRequest(
                tenantId,
                vendorReference,
                payoutDate,
                baseAmountMinor,
                gstInputTaxMinor,
                tdsWithheldMinor,
                makerId)) {
            throw new PayoutConflictException("The idempotency key is already used for another payout request");
        }
        return existing;
    }

    private void setTenant(UUID tenantId) {
        jdbcTemplate.queryForObject(
                "select set_config('app.tenant_id', ?, true)", String.class, tenantId.toString());
    }

    private String idempotencyKey(String value) {
        if (value == null || value.isBlank() || value.length() > 200) {
            throw new PayoutRequestException("Idempotency-Key must contain between 1 and 200 characters");
        }
        return value.trim();
    }

    private ObjectNode event(VendorPayout payout) {
        ObjectNode payload = jsonMapper.createObjectNode()
                .put("payoutId", payout.id().toString())
                .put("status", payout.status().name())
                .put("baseAmountMinor", payout.baseAmountMinor())
                .put("gstInputTaxMinor", payout.gstInputTaxMinor())
                .put("tdsWithheldMinor", payout.tdsWithheldMinor())
                .put("netAmountMinor", payout.netAmountMinor());
        if (payout.checkerId() != null) {
            payload.put("checkerId", payout.checkerId().toString());
        }
        if (payout.ledgerTransactionId() != null) {
            payload.put("ledgerTransactionId", payout.ledgerTransactionId().toString());
        }
        return payload;
    }
}
