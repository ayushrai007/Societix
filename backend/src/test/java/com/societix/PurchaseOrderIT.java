package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-115 part 2 acceptance tests: purchase orders with lines from an approved request's selected
 * quotation or standalone, approved through their own SOC-114 chain; amendments approved again; goods
 * receipts that cannot exceed what remains without a separate approval; vendor bills linked to an
 * order and kept within its last issued revision; an approved request with a live order cannot be cancelled; idempotency and tenancy.
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PurchaseOrderIT {

    private static final byte[] PDF = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n".getBytes(StandardCharsets.US_ASCII);

    private final MockMvc mvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbc;

    @Autowired
    PurchaseOrderIT(MockMvc mvc, SocietyOnboardingService onboarding, JdbcTemplate jdbc, JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager) {
        this.mvc = mvc;
        this.jdbc = jdbc;
        this.fixtures = new SocietyFixtures(onboarding, jdbc, jsonMapper, transactionManager);
    }

    // AC 1 (orders): an order from an approved request copies the selected quotation and is approved
    // through its own chain; the request cannot be cancelled while the order is live.
    @Test
    void anOrderFromAnApprovedRequestTakesTheSelectedQuotationAndIsApprovedOnItsOwn() throws Exception {
        Fixture f = fixture();
        Approved approved = approvedRequest(f, "a");

        // A request that is still a draft is not ordered.
        UUID draft = id(read(raiseRequest(f, "draft-req").andExpect(status().isCreated())));
        raiseFrom(f, draft, "from-draft").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-PURCHASE-ORDER"));

        JsonNode order = read(raiseFrom(f, approved.request(), "order-a").andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.number").value(1))
                .andExpect(jsonPath("$.vendorId").value(approved.vendor().toString()))
                .andExpect(jsonPath("$.quotationId").value(approved.quotation().toString()))
                .andExpect(jsonPath("$.deliveryTerms").value("7 days"))
                .andExpect(jsonPath("$.lines.length()").value(1))
                .andExpect(jsonPath("$.lines[0].hsnSac").value("8413"))
                .andExpect(jsonPath("$.lines[0].cgstMinor").value(157_500))
                .andExpect(jsonPath("$.totalMinor").value(2_065_000)));
        UUID orderId = id(order);
        assertThat(order.get("lines").get(0).get("requestLineId").asString())
                .isEqualTo(approved.pumpLine().toString());
        // A request has one order that is not cancelled.
        raiseFrom(f, approved.request(), "order-a-again").andExpect(status().isConflict());

        // The quotation's lines stay until the order is issued; its other terms may change.
        updateOrder(f, orderId, standaloneLines()).andExpect(status().isConflict());
        perform(put("/api/v1/purchase-orders/{id}", orderId).contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", orderVersion(f, orderId),
                        "expectedDelivery", "2099-01-31", "deliveryTerms", "Deliver to the pump room"))), f.treasurer)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveryTerms").value("Deliver to the pump room"))
                .andExpect(jsonPath("$.lines.length()").value(1));

        submitOrder(f, f.secretary, orderId, "submit-a").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUBMITTED"))
                .andExpect(jsonPath("$.revisions[0].amendment").value(false));
        UUID roundId = orderRound(f, orderId, 1);
        JsonNode round = read(perform(get("/api/v1/approvals/{id}", roundId), f.checker).andExpect(status().isOk()));
        assertThat(round.get("subjectType").asString()).isEqualTo("PURCHASE_ORDER");
        assertThat(round.get("amountMinor").asLong()).isEqualTo(2_065_000);
        // Neither the raiser nor the submitter decides.
        decide(f.treasurer, roundId, "APPROVE", null, "own-a").andExpect(status().isConflict());
        decide(f.secretary, roundId, "APPROVE", null, "sub-a").andExpect(status().isConflict());
        decide(f.checker, roundId, "APPROVE", null, "approve-a").andExpect(status().isOk());
        perform(get("/api/v1/purchase-orders/{id}", orderId), f.auditor).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ISSUED"))
                .andExpect(jsonPath("$.issuedRevision").value(1))
                .andExpect(jsonPath("$.revisions[0].outcome").value("APPROVED"));

        // The approved request cannot be cancelled while its order is live, in the API or the database.
        cancelRequest(f, approved.request(), "cancel-req").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("purchase order")));
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> jdbc.update("update purchase_request set "
                + "status = 'CANCELLED', cancelled_by = ?, cancelled_at = now(), cancel_reason = 'x' where id = ?",
                f.treasurer.userId(), approved.request()))).hasStackTraceContaining("cannot be cancelled");

        // Once the order is cancelled (nothing was received), the request can be cancelled too.
        cancelOrder(f, orderId, "Vendor withdrew", "cancel-order-a").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        cancelRequest(f, approved.request(), "cancel-req-2").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        assertThat(audit(f, "purchase_order", orderId)).containsExactly(
                "PURCHASE_ORDER_SUBMITTED", "PURCHASE_ORDER_ISSUED", "PURCHASE_ORDER_CANCELLED");
        assertThat(events(f, "orderId", orderId)).containsExactly("treasury.purchase-order.submitted",
                "treasury.purchase-order.issued", "treasury.purchase-order.cancelled");
    }

    // AC 3: a receipt cannot exceed the remaining ordered quantity without a separate approval.
    @Test
    void aReceiptBeyondWhatRemainsWaitsForItsOwnApproval() throws Exception {
        Fixture f = fixture();
        UUID orderId = issuedStandalone(f, "recv");
        JsonNode order = read(perform(get("/api/v1/purchase-orders/{id}", orderId), f.treasurer));
        UUID cement = UUID.fromString(order.get("lines").get(0).get("id").asString());
        UUID sand = UUID.fromString(order.get("lines").get(1).get("id").asString());
        long cementTotal = order.get("lines").get(0).get("lineTotalMinor").asLong();

        receive(f, orderId, orderVersion(f, orderId) - 1, "stale", line(cement, "4")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-STALE-VERSION"));
        receive(f, orderId, orderVersion(f, orderId), "r1", line(cement, "4")).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("RECORDED"))
                .andExpect(jsonPath("$.lines[0].remainingBefore").value(10.0));
        perform(get("/api/v1/purchase-orders/{id}", orderId), f.treasurer)
                .andExpect(jsonPath("$.status").value("PART_RECEIVED"))
                .andExpect(jsonPath("$.lines[0].receivedQty").value(4.0))
                .andExpect(jsonPath("$.lines[0].remainingQty").value(6.0));

        // 8 more where 6 remain: the receipt waits, for the value of the 2 beyond.
        JsonNode held = read(receive(f, orderId, orderVersion(f, orderId), "r2", line(cement, "8"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING_APPROVAL"))
                .andExpect(jsonPath("$.lines[0].excessQty").value(2.0)));
        assertThat(held.get("excessMinor").asLong()).isEqualTo(Math.round(cementTotal * 2 / 10.0));
        UUID heldRound = UUID.fromString(held.get("approvalRoundId").asString());
        JsonNode round = read(perform(get("/api/v1/approvals/{id}", heldRound), f.checker));
        assertThat(round.get("subjectType").asString()).isEqualTo("GOODS_RECEIPT");
        assertThat(round.get("amountMinor").asLong()).isEqualTo(held.get("excessMinor").asLong());
        // Nothing else happens to the order while it waits.
        receive(f, orderId, orderVersion(f, orderId), "r3", line(sand, "1")).andExpect(status().isConflict());
        command(f, orderId, "amend", null, "amend-held").andExpect(status().isConflict());
        command(f, orderId, "close", "Short", "close-held").andExpect(status().isConflict());
        // The person who recorded it does not decide; a rejection leaves nothing received.
        decide(f.treasurer, heldRound, "APPROVE", null, "own-receipt").andExpect(status().isConflict());
        decide(f.checker, heldRound, "REJECT", "Return the extra bags", "reject-receipt").andExpect(status().isOk());
        perform(get("/api/v1/purchase-orders/{id}/receipts/{r}", orderId, id(held)), f.auditor)
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.decisionReason").value("Return the extra bags"));
        perform(get("/api/v1/purchase-orders/{id}", orderId), f.treasurer)
                .andExpect(jsonPath("$.lines[0].receivedQty").value(4.0));

        // Recorded again and approved: the excess counts, and the line shows it.
        UUID again = id(read(receive(f, orderId, orderVersion(f, orderId), "r4", line(cement, "8"))
                .andExpect(jsonPath("$.status").value("PENDING_APPROVAL"))));
        decide(f.checker, receiptRound(f, again), "APPROVE", null, "approve-receipt").andExpect(status().isOk());
        perform(get("/api/v1/purchase-orders/{id}", orderId), f.treasurer)
                .andExpect(jsonPath("$.status").value("PART_RECEIVED"))
                .andExpect(jsonPath("$.lines[0].receivedQty").value(12.0))
                .andExpect(jsonPath("$.lines[0].remainingQty").value(-2.0));
        UUID sandReceipt = id(read(receive(f, orderId, orderVersion(f, orderId), "r5", line(sand, "1"))
                .andExpect(jsonPath("$.status").value("RECORDED"))));
        perform(get("/api/v1/purchase-orders/{id}", orderId), f.treasurer)
                .andExpect(jsonPath("$.status").value("RECEIVED"));

        // The database refuses a counted receipt beyond what remains without that approval.
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> {
            UUID receipt = UUID.randomUUID();
            jdbc.update("insert into goods_receipt (tenant_id, id, number, order_id, received_on, status, recorded_by) "
                    + "values (?, ?, 99, ?, current_date, 'RECORDED', ?)", f.tenant, receipt, orderId,
                    f.treasurer.userId());
            jdbc.update("insert into goods_receipt_line (tenant_id, receipt_id, line_no, order_line_id, qty, "
                    + "remaining_before) values (?, ?, 1, ?, 1, 100)", f.tenant, receipt, sand);
            return null;
        })).hasStackTraceContaining("cannot exceed the quantity that remains");
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> jdbc.update(
                "update goods_receipt_line set qty = 1 where order_line_id = ?", cement)))
                .isInstanceOf(DataAccessException.class);

        // A reversal stops a receipt counting.
        perform(post("/api/v1/purchase-orders/{id}/receipts/{r}/reverse", orderId, sandReceipt)
                .header("Idempotency-Key", "reverse-sand").contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", 0, "reason", "Wrong grade"))), f.treasurer)
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REVERSED"));
        perform(get("/api/v1/purchase-orders/{id}", orderId), f.treasurer)
                .andExpect(jsonPath("$.status").value("PART_RECEIVED"))
                .andExpect(jsonPath("$.lines[1].receivedQty").value(0.0));
        assertThat(audit(f, "goods_receipt", id(held))).containsExactly("GOODS_RECEIPT_HELD", "GOODS_RECEIPT_REJECTED");
        assertThat(audit(f, "goods_receipt", again)).containsExactly("GOODS_RECEIPT_HELD", "GOODS_RECEIPT_RECORDED");
        assertThat(audit(f, "goods_receipt", sandReceipt))
                .containsExactly("GOODS_RECEIPT_RECORDED", "GOODS_RECEIPT_REVERSED");
    }

    // The amendment rule: an issued order returns to draft as the next revision and is approved again.
    @Test
    void anAmendmentIsTheNextRevisionAndNeedsApprovalAgain() throws Exception {
        Fixture f = fixture();
        UUID orderId = issuedStandalone(f, "amend");
        JsonNode order = read(perform(get("/api/v1/purchase-orders/{id}", orderId), f.treasurer));
        UUID cement = UUID.fromString(order.get("lines").get(0).get("id").asString());
        UUID sand = UUID.fromString(order.get("lines").get(1).get("id").asString());
        receive(f, orderId, orderVersion(f, orderId), "amend-r1", line(cement, "3")).andExpect(status().isCreated());

        command(f, orderId, "amend", null, "amend-1").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.revision").value(2))
                .andExpect(jsonPath("$.issuedRevision").value(1));
        // Nothing is received against terms being changed.
        receive(f, orderId, orderVersion(f, orderId), "amend-r2", line(cement, "1")).andExpect(status().isConflict());
        // A line never goes below what was received, and a line with receipts stays.
        updateOrder(f, orderId, List.of(orderLine(cement, "Cement bags", "2", 40_000),
                orderLine(sand, "River sand", "1", 300_000))).andExpect(status().isConflict());
        updateOrder(f, orderId, List.of(orderLine(sand, "River sand", "1", 300_000))).andExpect(status().isConflict());
        updateOrder(f, orderId, List.of(orderLine(cement, "Cement bags", "5", 40_000),
                orderLine(sand, "River sand", "1", 300_000), orderLine(null, "Gravel", "2", 50_000)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lines.length()").value(3))
                .andExpect(jsonPath("$.lines[0].id").value(cement.toString()))
                .andExpect(jsonPath("$.lines[0].receivedQty").value(3.0));

        submitOrder(f, f.treasurer, orderId, "amend-submit-1").andExpect(status().isOk())
                .andExpect(jsonPath("$.revisions[1].revision").value(2))
                .andExpect(jsonPath("$.revisions[1].amendment").value(true));
        decide(f.checker, orderRound(f, orderId, 2), "REJECT", "Gravel is not needed", "amend-reject")
                .andExpect(status().isOk());
        perform(get("/api/v1/purchase-orders/{id}", orderId), f.treasurer)
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.revision").value(3));
        submitOrder(f, f.treasurer, orderId, "amend-submit-2").andExpect(status().isOk());
        decide(f.checker, orderRound(f, orderId, 3), "APPROVE", null, "amend-approve").andExpect(status().isOk());
        JsonNode amended = read(perform(get("/api/v1/purchase-orders/{id}", orderId), f.treasurer)
                .andExpect(jsonPath("$.status").value("PART_RECEIVED"))
                .andExpect(jsonPath("$.issuedRevision").value(3)));
        assertThat(order.get("totalMinor").asLong()).isEqualTo(768_000);
        assertThat(amended.get("totalMinor").asLong()).isEqualTo(208_000 + 360_000 + 110_000);
        JsonNode first = read(perform(get("/api/v1/purchase-orders/{id}/revisions/1", orderId), f.auditor)
                .andExpect(status().isOk()));
        assertThat(first.get("terms").get("lines")).hasSize(2);
        assertThat(audit(f, "purchase_order", orderId)).containsExactly("PURCHASE_ORDER_SUBMITTED",
                "PURCHASE_ORDER_ISSUED", "PURCHASE_ORDER_AMENDMENT_STARTED", "PURCHASE_ORDER_SUBMITTED",
                "PURCHASE_ORDER_RETURNED", "PURCHASE_ORDER_SUBMITTED", "PURCHASE_ORDER_ISSUED");

        // Received goods: cancelling is refused, closing short is the way out, and then nothing changes.
        command(f, orderId, "cancel", "Not needed", "amend-cancel").andExpect(status().isConflict());
        command(f, orderId, "close", "Remaining cement not needed", "amend-close").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        receive(f, orderId, orderVersion(f, orderId), "after-close", line(sand, "1")).andExpect(status().isConflict());
        command(f, orderId, "amend", null, "amend-closed").andExpect(status().isConflict());
    }

    // A submitted order cancelled closes its round; a draft cancels too.
    @Test
    void cancellingASubmittedOrderClosesItsRound() throws Exception {
        Fixture f = fixture();
        UUID orderId = id(read(raiseStandalone(f, "cancel-sub").andExpect(status().isCreated())));
        submitOrder(f, f.treasurer, orderId, "cancel-sub-submit").andExpect(status().isOk());
        UUID roundId = orderRound(f, orderId, 1);
        command(f, orderId, "cancel", " ", "cancel-blank").andExpect(status().isBadRequest());
        String cancel = fixtures.json(Map.of("expectedVersion", orderVersion(f, orderId), "reason", "Duplicate order"));
        for (String replayed : List.of("false", "true")) {
            ResultActions result = perform(post("/api/v1/purchase-orders/{id}/cancel", orderId)
                    .header("Idempotency-Key", "cancel-sub-1").contentType(MediaType.APPLICATION_JSON).content(cancel),
                    f.treasurer).andExpect(status().isOk())
                    .andExpect(jsonPath("$.revisions[0].outcome").value("CANCELLED"));
            if (replayed.equals("true")) {
                result.andExpect(header().string("Idempotent-Replayed", "true"));
            }
        }
        assertThat(fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select status from approval_round where id = ?", String.class, roundId))).isEqualTo("CLOSED");
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> jdbc.update(
                "update purchase_order set status = 'DRAFT' where id = ?", orderId)))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> jdbc.update(
                "delete from purchase_order_line where order_id = ?", orderId)))
                .isInstanceOf(DataAccessException.class);
    }

    // SOC-113: a vendor bill points at an issued order of its vendor, within the order's total.
    @Test
    void vendorBillsLinkToAnIssuedOrderOfTheSameVendor() throws Exception {
        Fixture f = fixture();
        UUID draft = id(read(raiseStandalone(f, "bill-draft").andExpect(status().isCreated())));
        UUID orderId = issuedStandalone(f, "bill");
        long total = read(perform(get("/api/v1/purchase-orders/{id}", orderId), f.treasurer))
                .get("totalMinor").asLong();

        bill(f, f.vendors.get(0), draft, "INV-1", 1000, "bill-1").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-VENDOR-BILL"));
        bill(f, f.vendors.get(1), orderId, "INV-2", 1000, "bill-2").andExpect(status().isBadRequest());
        bill(f, f.vendors.get(0), UUID.randomUUID(), "INV-3", 1000, "bill-3").andExpect(status().isBadRequest());
        JsonNode linked = read(bill(f, f.vendors.get(0), orderId, "INV-4", total - 1000, "bill-4")
                .andExpect(status().isCreated()));
        assertThat(linked.get("poId").asString()).isEqualTo(orderId.toString());
        bill(f, f.vendors.get(0), orderId, "INV-5", 1001, "bill-5").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("more than its total")));
        bill(f, f.vendors.get(0), orderId, "INV-6", 1000, "bill-6").andExpect(status().isCreated());
        // An order with live bills is not cancelled.
        command(f, orderId, "cancel", "Not needed", "bill-cancel").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("vendor bills")));
    }

    // An amendment nobody has approved raises nothing: bills stay within the last issued revision's total.
    @Test
    void billsStayWithinTheIssuedRevisionUntilAnAmendmentIsIssued() throws Exception {
        Fixture f = fixture();
        UUID vendor = f.vendors.get(0);
        // An order waiting for its first approval was never issued, so it takes no bill.
        UUID first = id(read(raiseStandalone(f, "cap-first").andExpect(status().isCreated())));
        submitOrder(f, f.treasurer, first, "cap-first-submit").andExpect(status().isOk());
        bill(f, vendor, first, "CAP-0", 1, "cap-0").andExpect(status().isConflict());

        UUID orderId = issuedStandalone(f, "cap");
        bill(f, vendor, orderId, "CAP-1", 700_000, "cap-1").andExpect(status().isCreated());
        amendTo(f, orderId, "20", "cap-up").andExpect(jsonPath("$.totalMinor").value(1_168_000));
        // The amendment is a draft: 768,000 still applies, in the API and the database.
        bill(f, vendor, orderId, "CAP-2", 68_001, "cap-2").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-VENDOR-BILL"))
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("total of 768000 in issued revision 1")));
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> insertBill(f, vendor, orderId, 68_001)))
                .hasStackTraceContaining("more than its issued total");
        // It waits for approval: the same, and what the issued revision allows still goes through.
        submitOrder(f, f.treasurer, orderId, "cap-up-submit").andExpect(status().isOk());
        bill(f, vendor, orderId, "CAP-3", 68_001, "cap-3").andExpect(status().isConflict());
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> insertBill(f, vendor, orderId, 68_001)))
                .hasStackTraceContaining("more than its issued total");
        bill(f, vendor, orderId, "CAP-4", 68_000, "cap-4").andExpect(status().isCreated());
        // Goods wait for the approval too, and an order with live bills is not cancelled meanwhile.
        UUID cement = lineId(f, orderId, 0);
        receive(f, orderId, orderVersion(f, orderId), "cap-recv", line(cement, "1")).andExpect(status().isConflict());
        command(f, orderId, "cancel", "Not needed", "cap-cancel").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("vendor bills")));

        // Rejected: the order is a draft of revision 3 and the old total stays.
        decide(f.checker, orderRound(f, orderId, 2), "REJECT", "Too much cement", "cap-reject")
                .andExpect(status().isOk());
        bill(f, vendor, orderId, "CAP-5", 1, "cap-5").andExpect(status().isConflict());
        // Withdrawn: the maker puts the issued terms back. The old total stays before and after approval.
        updateOrder(f, orderId, cementLines(f, orderId, "10")).andExpect(status().isOk());
        bill(f, vendor, orderId, "CAP-6", 1, "cap-6").andExpect(status().isConflict());
        submitOrder(f, f.treasurer, orderId, "cap-back-submit").andExpect(status().isOk());
        decide(f.checker, orderRound(f, orderId, 3), "APPROVE", null, "cap-back").andExpect(status().isOk());
        bill(f, vendor, orderId, "CAP-7", 1, "cap-7").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("total of 768000 in issued revision 3")));

        // Issued: from now on the new total applies, to the paisa.
        amendTo(f, orderId, "20", "cap-up-2");
        submitOrder(f, f.treasurer, orderId, "cap-up-2-submit").andExpect(status().isOk());
        decide(f.checker, orderRound(f, orderId, 4), "APPROVE", null, "cap-up-2-approve").andExpect(status().isOk());
        bill(f, vendor, orderId, "CAP-8", 400_001, "cap-8").andExpect(status().isConflict());
        bill(f, vendor, orderId, "CAP-9", 400_000, "cap-9").andExpect(status().isCreated());
        bill(f, vendor, orderId, "CAP-10", 1, "cap-10").andExpect(status().isConflict());
    }

    // A smaller amendment is not issued below the bills that count; down to exactly them it is.
    @Test
    void anAmendmentIsNotIssuedBelowTheOrdersLiveBills() throws Exception {
        Fixture f = fixture();
        UUID vendor = f.vendors.get(0);
        UUID orderId = issuedStandalone(f, "less");
        UUID approvedBill = id(read(bill(f, vendor, orderId, "LESS-1", 500_000, "less-1")
                .andExpect(status().isCreated())));
        perform(post("/api/v1/vendor-bills/{id}/approve", approvedBill).header("Idempotency-Key", "less-1-approve")
                .header("If-Match", "\"0\""), f.checker).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        UUID draftBill = id(read(bill(f, vendor, orderId, "LESS-2", 68_000, "less-2").andExpect(status().isCreated())));
        amendTo(f, orderId, "5", "less").andExpect(jsonPath("$.totalMinor").value(568_000));
        // Until the smaller amendment is issued, the issued total still applies.
        UUID extraBill = id(read(bill(f, vendor, orderId, "LESS-3", 1, "less-3").andExpect(status().isCreated())));
        submitOrder(f, f.treasurer, orderId, "less-submit").andExpect(status().isOk());
        UUID round = orderRound(f, orderId, 2);

        decide(f.checker, round, "APPROVE", null, "less-approve-1").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT"))
                .andExpect(jsonPath("$.detail").value(Matchers.containsString(
                        "already come to 568001 paise, more than the amended total of 568000")));
        // The refused approval left nothing behind: the round still waits and revision 1 still stands.
        perform(get("/api/v1/purchase-orders/{id}", orderId), f.auditor)
                .andExpect(jsonPath("$.status").value("SUBMITTED"))
                .andExpect(jsonPath("$.issuedRevision").value(1))
                .andExpect(jsonPath("$.revisions[1].outcome").value("PENDING"));
        assertThat(fixtures.count(f.tenant, "approval_decision", "round_id = ?", round)).isZero();
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> issueInDatabase(f, orderId)))
                .hasStackTraceContaining("cannot be issued below the order's vendor bills");

        // Cancelling one paisa of bills leaves exactly the new total, which is issued.
        cancelBill(f, extraBill, "less-cancel-3").andExpect(status().isOk());
        decide(f.checker, round, "APPROVE", null, "less-approve-2").andExpect(status().isOk());
        perform(get("/api/v1/purchase-orders/{id}", orderId), f.auditor)
                .andExpect(jsonPath("$.status").value("ISSUED"))
                .andExpect(jsonPath("$.issuedRevision").value(2));
        bill(f, vendor, orderId, "LESS-4", 1, "less-4").andExpect(status().isConflict());
        // Cancelled bills, a draft or an approved one, free their amount and no more.
        cancelBill(f, draftBill, "less-cancel-2").andExpect(status().isOk());
        cancelBill(f, approvedBill, "less-cancel-1").andExpect(status().isOk());
        bill(f, vendor, orderId, "LESS-5", 568_001, "less-5").andExpect(status().isConflict());
        bill(f, vendor, orderId, "LESS-6", 568_000, "less-6").andExpect(status().isCreated());
    }

    // Concurrency: whichever of a bill and a smaller amendment takes the order's lock first, the other
    // waits and is then checked against what the first committed.
    @Test
    void aBillAndASmallerAmendmentCannotPassTheirChecksTogether() throws Exception {
        Fixture f = fixture();
        UUID vendor = f.vendors.get(0);
        UUID billFirst = submittedDecrease(f, "bill-first");
        assertThat(race(f, () -> code(bill(f, vendor, billFirst, "RACE-1", 568_001, "race-1")),
                () -> code(decide(f.checker, orderRound(f, billFirst, 2), "APPROVE", null, "race-approve-1"))))
                .containsExactly(201, 409);
        assertThat(issuedRevision(f, billFirst)).isEqualTo(1);

        UUID issueFirst = submittedDecrease(f, "issue-first");
        assertThat(race(f, () -> code(decide(f.checker, orderRound(f, issueFirst, 2), "APPROVE", null,
                "race-approve-2")), () -> code(bill(f, vendor, issueFirst, "RACE-2", 568_001, "race-2"))))
                .containsExactly(200, 409);
        assertThat(issuedRevision(f, issueFirst)).isEqualTo(2);
        assertThat(fixtures.count(f.tenant, "vendor_bill", "po_id = ?", issueFirst)).isZero();
    }

    // The same two orders on the database's own guards, with no service lock taken first.
    @Test
    void theDatabaseGuardsHoldWhenABillAndASmallerAmendmentMeet() throws Exception {
        Fixture f = fixture();
        UUID vendor = f.vendors.get(0);
        UUID billFirst = submittedDecrease(f, "db-bill-first");
        assertThatThrownBy(() -> race(f, () -> insertBill(f, vendor, billFirst, 568_001),
                () -> fixtures.inTenant(f.tenant, () -> issueInDatabase(f, billFirst))))
                .hasStackTraceContaining("cannot be issued below the order's vendor bills");
        assertThat(issuedRevision(f, billFirst)).isEqualTo(1);
        assertThat(fixtures.count(f.tenant, "vendor_bill", "po_id = ?", billFirst)).isEqualTo(1);

        UUID issueFirst = submittedDecrease(f, "db-issue-first");
        assertThatThrownBy(() -> race(f, () -> issueInDatabase(f, issueFirst),
                () -> fixtures.inTenant(f.tenant, () -> insertBill(f, vendor, issueFirst, 568_001))))
                .hasStackTraceContaining("more than its issued total");
        assertThat(issuedRevision(f, issueFirst)).isEqualTo(2);

        // Two bills that only fit one at a time.
        UUID twoBills = issuedStandalone(f, "db-two-bills");
        assertThatThrownBy(() -> race(f, () -> insertBill(f, vendor, twoBills, 400_000),
                () -> fixtures.inTenant(f.tenant, () -> insertBill(f, vendor, twoBills, 400_000))))
                .hasStackTraceContaining("more than its issued total");
        assertThat(fixtures.count(f.tenant, "vendor_bill", "po_id = ?", twoBills)).isEqualTo(1);
    }

    // Mandatory idempotency: a repeated create or receipt with the same key makes nothing twice.
    @Test
    void repeatedCommandsWithTheSameKeyMakeNothingTwice() throws Exception {
        Fixture f = fixture();
        UUID first = id(read(raiseStandalone(f, "same-order").andExpect(status().isCreated())));
        assertThat(id(read(raiseStandalone(f, "same-order").andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))))).isEqualTo(first);
        assertThat(fixtures.count(f.tenant, "purchase_order", "true")).isEqualTo(1);

        UUID orderId = issuedStandalone(f, "same-recv");
        UUID cement = UUID.fromString(read(perform(get("/api/v1/purchase-orders/{id}", orderId), f.treasurer))
                .get("lines").get(0).get("id").asString());
        long version = orderVersion(f, orderId);
        UUID receipt = id(read(receive(f, orderId, version, "same-receipt", line(cement, "2"))
                .andExpect(status().isCreated())));
        assertThat(id(read(receive(f, orderId, version, "same-receipt", line(cement, "2"))
                .andExpect(header().string("Idempotent-Replayed", "true"))))).isEqualTo(receipt);
        assertThat(fixtures.count(f.tenant, "goods_receipt", "order_id = ?", orderId)).isEqualTo(1);
    }

    @Test
    void onlyMakersRaiseAndReceiveAndReadersRead() throws Exception {
        Fixture f = fixture();
        Member manager = fixtures.member(f.tenant, "FACILITY_MANAGER");
        perform(post("/api/v1/purchase-orders").header("Idempotency-Key", "fm").contentType(MediaType.APPLICATION_JSON)
                .content(standaloneBody(f.vendors.get(0))), manager).andExpect(status().isForbidden());
        perform(post("/api/v1/purchase-orders").header("Idempotency-Key", "cm").contentType(MediaType.APPLICATION_JSON)
                .content(standaloneBody(f.vendors.get(0))), f.checker).andExpect(status().isForbidden());
        perform(get("/api/v1/purchase-orders"), manager).andExpect(status().isForbidden());
        UUID orderId = id(read(raiseStandalone(f, "roles").andExpect(status().isCreated())));
        perform(get("/api/v1/purchase-orders?status=DRAFT"), f.auditor).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(orderId.toString()));
        // Both a request and a vendor, or neither, is refused.
        perform(post("/api/v1/purchase-orders").header("Idempotency-Key", "neither")
                .contentType(MediaType.APPLICATION_JSON).content("{\"orderDate\": \"2026-12-20\"}"), f.treasurer)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-PURCHASE-ORDER"));
        // The database checks the order's amounts against its lines at commit.
        assertThatThrownBy(() -> fixtures.inTenant(f.tenant, () -> jdbc.update(
                "update purchase_order set amount_minor = amount_minor + 1 where id = ?", orderId)))
                .isInstanceOf(DataAccessException.class);
    }

    // Mandatory tenancy: society B can neither read nor write society A's orders and receipts.
    @Test
    void ordersAndReceiptsStayInTheirSociety() throws Exception {
        Fixture a = fixture();
        Fixture b = fixture();
        UUID orderId = issuedStandalone(a, "tenancy");
        UUID cement = UUID.fromString(read(perform(get("/api/v1/purchase-orders/{id}", orderId), a.treasurer))
                .get("lines").get(0).get("id").asString());
        UUID receipt = id(read(receive(a, orderId, orderVersion(a, orderId), "a-recv", line(cement, "1"))
                .andExpect(status().isCreated())));

        perform(get("/api/v1/purchase-orders/{id}", orderId), b.treasurer).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOC-404-NOT-FOUND-PURCHASE-ORDER"));
        perform(get("/api/v1/purchase-orders/{id}/receipts", orderId), b.treasurer).andExpect(status().isNotFound());
        perform(get("/api/v1/purchase-orders/{id}/receipts/{r}", orderId, receipt), b.treasurer)
                .andExpect(status().isNotFound());
        perform(get("/api/v1/purchase-orders/{id}/revisions/1", orderId), b.treasurer).andExpect(status().isNotFound());
        receive(b, orderId, 0, "b-recv", line(cement, "1")).andExpect(status().isNotFound());
        command(b, orderId, "cancel", "Not ours", "b-cancel").andExpect(status().isNotFound());
        perform(get("/api/v1/purchase-orders"), b.treasurer).andExpect(jsonPath("$.items").isEmpty());
        bill(b, b.vendors.get(0), orderId, "B-INV", 100, "b-bill").andExpect(status().isBadRequest());
        // Nor in the database, where society A's bills are not counted for society B either.
        assertThatThrownBy(() -> fixtures.inTenant(b.tenant, () -> insertBill(b, b.vendors.get(0), orderId, 100)))
                .hasStackTraceContaining("names an issued purchase order of the same vendor");
        bill(a, a.vendors.get(0), orderId, "A-INV", 100, "a-bill").andExpect(status().isCreated());
        String billed = "select purchase_order_billed(?, ?)";
        assertThat(fixtures.inTenant(a.tenant, () -> jdbc.queryForObject(billed, Long.class, a.tenant, orderId)))
                .isEqualTo(100);
        assertThat(fixtures.inTenant(b.tenant, () -> jdbc.queryForObject(billed, Long.class, a.tenant, orderId)))
                .isZero();

        for (String table : List.of("purchase_order", "purchase_order_line", "purchase_order_revision",
                "goods_receipt", "goods_receipt_line")) {
            assertThat(fixtures.count(b.tenant, table, "tenant_id = ?", a.tenant)).as(table).isZero();
            assertThat(fixtures.count(a.tenant, table, "tenant_id = ?", a.tenant)).as(table).isPositive();
            assertThat(fixtures.count(null, table, "true")).as(table + " with no society").isZero();
        }
        assertThat(fixtures.inTenant(b.tenant, () -> jdbc.update(
                "update purchase_order set delivery_terms = 'x' where id = ?", orderId))).isZero();
        assertThatThrownBy(() -> fixtures.inTenant(b.tenant, () -> jdbc.update("""
                insert into purchase_order (tenant_id, id, number, vendor_id, order_date, amount_minor, gst_minor,
                    created_by)
                values (?, ?, 99, ?, current_date, 0, 0, ?)
                """, a.tenant, UUID.randomUUID(), a.vendors.get(0), b.treasurer.userId())))
                .isInstanceOf(DataAccessException.class);
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    private record Fixture(UUID tenant, Member treasurer, Member secretary, Member accountant, Member checker,
            Member auditor, List<UUID> vendors) {}

    private record Approved(UUID request, UUID quotation, UUID vendor, UUID pumpLine) {}

    private Fixture fixture() {
        UUID tenant = fixtures.society();
        List<UUID> vendors = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            int number = index;
            vendors.add(fixtures.inTenant(tenant, () ->
                    VendorTestData.vendorWithBankAccount(jdbc, tenant, "order-vendor-" + number)));
        }
        return new Fixture(tenant, fixtures.member(tenant, "TREASURER"), fixtures.member(tenant, "SECRETARY"),
                fixtures.member(tenant, "ACCOUNTANT"), fixtures.member(tenant, "COMMITTEE_MEMBER"),
                fixtures.member(tenant, "AUDITOR"), vendors);
    }

    /** A purchase request with three quotations, the second selected, approved by the checker. */
    private Approved approvedRequest(Fixture f, String key) throws Exception {
        JsonNode request = read(raiseRequest(f, "req-" + key).andExpect(status().isCreated()));
        UUID requestId = id(request);
        List<UUID> quotations = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            quotations.add(id(read(perform(post("/api/v1/purchase-requests/{id}/quotations", requestId)
                    .header("Idempotency-Key", "quote-" + key + index).contentType(MediaType.APPLICATION_JSON)
                    .content(quotationBody(f.vendors.get(index), document(f.treasurer))), f.treasurer)
                    .andExpect(status().isCreated()))));
        }
        UUID selected = quotations.get(1);
        perform(post("/api/v1/purchase-requests/{id}/quotations/{q}/status", requestId, selected)
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"SELECTED\",\"expectedVersion\":"
                        + fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                                "select version from quotation where id = ?", Long.class, selected)) + "}"), f.treasurer)
                .andExpect(status().isOk());
        perform(post("/api/v1/purchase-requests/{id}/submit", requestId).header("Idempotency-Key", "submit-" + key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":" + requestVersion(f, requestId)
                        + "}"), f.treasurer).andExpect(status().isOk());
        UUID round = fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select approval_round_id from purchase_request_revision where request_id = ?", UUID.class, requestId));
        decide(f.checker, round, "APPROVE", null, "approve-req-" + key).andExpect(status().isOk());
        return new Approved(requestId, selected, f.vendors.get(1),
                UUID.fromString(request.get("lines").get(0).get("id").asString()));
    }

    private ResultActions raiseRequest(Fixture f, String key) throws Exception {
        return perform(post("/api/v1/purchase-requests").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"title": "Replace terrace water pump", "kind": "GOODS", "priority": "HIGH",
                         "lines": [{"description": "1.5 HP monoblock pump", "qty": 1, "uom": "NOS",
                                    "estRateMinor": 1850000, "hsnSac": "8413"}]}
                        """), f.treasurer);
    }

    private static String quotationBody(UUID vendorId, UUID document) {
        return """
                {"vendorId": "%s", "quoteDate": "2026-12-20", "validUntil": "2099-01-19",
                 "paymentTerms": "50%% advance", "deliveryTerms": "7 days", "documentId": "%s",
                 "lines": [{"requestLineNo": 1, "description": "1.5 HP monoblock pump", "hsnSac": "8413", "qty": 1,
                            "uom": "NOS", "rateMinor": 1800000, "discountMinor": 50000, "cgstMinor": 157500,
                            "sgstMinor": 157500, "igstMinor": 0}]}
                """.formatted(vendorId, document);
    }

    private ResultActions raiseFrom(Fixture f, UUID requestId, String key) throws Exception {
        return perform(post("/api/v1/purchase-orders").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"requestId\": \"" + requestId + "\"}"), f.treasurer);
    }

    private static List<Map<String, Object>> standaloneLines() {
        return List.of(orderLine(null, "Cement bags", "10", 40_000), orderLine(null, "River sand", "1", 300_000));
    }

    private static Map<String, Object> orderLine(UUID id, String description, String qty, long rate) {
        java.util.HashMap<String, Object> line = new java.util.HashMap<>(Map.of("description", description,
                "qty", new java.math.BigDecimal(qty), "uom", "NOS", "rateMinor", rate, "discountMinor", 0,
                "cgstMinor", rate / 10, "sgstMinor", rate / 10, "igstMinor", 0));
        if (id != null) {
            line.put("id", id);
        }
        return line;
    }

    private String standaloneBody(UUID vendorId) {
        return fixtures.json(Map.of("vendorId", vendorId, "orderDate", "2026-12-20", "deliveryTerms", "Site gate",
                "lines", standaloneLines()));
    }

    private ResultActions raiseStandalone(Fixture f, String key) throws Exception {
        return perform(post("/api/v1/purchase-orders").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(standaloneBody(f.vendors.get(0))), f.treasurer);
    }

    /** A standalone order of 10 cement bags and 1 load of sand from the first vendor, approved by the checker. */
    private UUID issuedStandalone(Fixture f, String key) throws Exception {
        UUID orderId = id(read(raiseStandalone(f, "order-" + key).andExpect(status().isCreated())));
        submitOrder(f, f.treasurer, orderId, "submit-" + key).andExpect(status().isOk());
        decide(f.checker, orderRound(f, orderId, 1), "APPROVE", null, "approve-" + key).andExpect(status().isOk());
        return orderId;
    }

    private ResultActions updateOrder(Fixture f, UUID orderId, List<Map<String, Object>> lines) throws Exception {
        return perform(put("/api/v1/purchase-orders/{id}", orderId).contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("expectedVersion", orderVersion(f, orderId), "orderDate", "2026-12-20",
                        "lines", lines))), f.treasurer);
    }

    private ResultActions submitOrder(Fixture f, Member submitter, UUID orderId, String key) throws Exception {
        return perform(post("/api/v1/purchase-orders/{id}/submit", orderId).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":" + orderVersion(f, orderId)
                        + "}"), submitter);
    }

    private ResultActions command(Fixture f, UUID orderId, String command, String reason, String key)
            throws Exception {
        long version = fixtures.inTenant(f.tenant, () -> jdbc.queryForList(
                "select version from purchase_order where id = ?", Long.class, orderId)).stream().findFirst()
                .orElse(0L);
        Map<String, Object> body = reason == null ? Map.of("expectedVersion", version)
                : Map.of("expectedVersion", version, "reason", reason);
        return perform(post("/api/v1/purchase-orders/{id}/" + command, orderId).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(fixtures.json(body)), f.treasurer);
    }

    private ResultActions cancelOrder(Fixture f, UUID orderId, String reason, String key) throws Exception {
        return command(f, orderId, "cancel", reason, key);
    }

    private ResultActions cancelRequest(Fixture f, UUID requestId, String key) throws Exception {
        return perform(post("/api/v1/purchase-requests/{id}/cancel", requestId).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(fixtures.json(Map.of(
                        "expectedVersion", requestVersion(f, requestId), "reason", "Not needed"))), f.treasurer);
    }

    private static Map<String, Object> line(UUID orderLineId, String qty) {
        return Map.of("orderLineId", orderLineId, "qty", new java.math.BigDecimal(qty));
    }

    @SafeVarargs
    private ResultActions receive(Fixture f, UUID orderId, long version, String key, Map<String, Object>... lines)
            throws Exception {
        return perform(post("/api/v1/purchase-orders/{id}/receipts", orderId).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(fixtures.json(Map.of("expectedOrderVersion", version,
                        "receivedOn", "2026-12-21", "lines", List.of(lines)))), f.treasurer);
    }

    private ResultActions bill(Fixture f, UUID vendorId, UUID orderId, String invoice, long gross, String key)
            throws Exception {
        return perform(post("/api/v1/vendor-bills").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(fixtures.json(Map.of("vendorId", vendorId,
                        "vendorInvoiceNo", invoice, "billDate", "2026-12-22", "dueOn", "2027-01-21",
                        "poId", orderId, "grossMinor", gross, "gstInputMinor", 0, "tdsMinor", 0))), f.treasurer);
    }

    /** Amends an issued order to {@code cement} bags, keeping the sand: 5 make 568,000, 10 768,000, 20 1,168,000. */
    private ResultActions amendTo(Fixture f, UUID orderId, String cement, String key) throws Exception {
        command(f, orderId, "amend", null, "amend-" + key).andExpect(status().isOk());
        return updateOrder(f, orderId, cementLines(f, orderId, cement)).andExpect(status().isOk());
    }

    /** The order's two current lines, with {@code qty} cement bags. */
    private List<Map<String, Object>> cementLines(Fixture f, UUID orderId, String qty) throws Exception {
        return List.of(orderLine(lineId(f, orderId, 0), "Cement bags", qty, 40_000),
                orderLine(lineId(f, orderId, 1), "River sand", "1", 300_000));
    }

    private UUID lineId(Fixture f, UUID orderId, int index) throws Exception {
        return UUID.fromString(read(perform(get("/api/v1/purchase-orders/{id}", orderId), f.treasurer))
                .get("lines").get(index).get("id").asString());
    }

    /** An order issued for 768,000 whose amendment to 568,000 waits for approval. */
    private UUID submittedDecrease(Fixture f, String key) throws Exception {
        UUID orderId = issuedStandalone(f, key);
        amendTo(f, orderId, "5", key);
        submitOrder(f, f.treasurer, orderId, key + "-less").andExpect(status().isOk());
        return orderId;
    }

    private Integer issuedRevision(Fixture f, UUID orderId) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select issued_revision from purchase_order where id = ?", Integer.class, orderId));
    }

    private ResultActions cancelBill(Fixture f, UUID billId, String key) throws Exception {
        long version = fixtures.rowVersion(f.tenant, "vendor_bill", billId);
        return perform(post("/api/v1/vendor-bills/{id}/cancel", billId).header("Idempotency-Key", key)
                .header("If-Match", "\"" + version + "\"").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\": \"Entered twice\"}"), f.treasurer);
    }

    /** A draft bill stored without the service, so only the database checks it. Runs in the caller's transaction. */
    private int insertBill(Fixture f, UUID vendorId, UUID orderId, long gross) {
        return jdbc.update("""
                insert into vendor_bill (id, tenant_id, vendor_id, vendor_invoice_no, bill_date, due_on, po_id,
                    gross_minor, expense_account_id, payable_account_id, maker_id, idempotency_key)
                values (?, ?, ?, ?, date '2026-12-22', date '2027-01-21', ?, ?,
                    (select id from ledger_account where code = '5000'),
                    (select id from ledger_account where code = '2000'), ?, ?)
                """, UUID.randomUUID(), f.tenant, vendorId, "DB-" + UUID.randomUUID(), orderId, gross,
                f.treasurer.userId(), UUID.randomUUID().toString());
    }

    /** Issues the submitted revision without the service, so only the database checks it. */
    private int issueInDatabase(Fixture f, UUID orderId) {
        jdbc.update("update purchase_order_revision set outcome = 'APPROVED', decided_by = ?, decided_at = now() "
                + "where order_id = ? and outcome = 'PENDING'", f.checker.userId(), orderId);
        return jdbc.update("update purchase_order set status = 'ISSUED', issued_revision = revision "
                + "where id = ? and status = 'SUBMITTED'", orderId);
    }

    /**
     * Runs {@code first} in a transaction that stays open until {@code second}, in a transaction of its
     * own, waits for a database lock; then commits it and gives both results. {@code second} must wait.
     */
    private List<Integer> race(Fixture f, Callable<Integer> first, Callable<Integer> second) throws Exception {
        CountDownLatch firstRan = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> one = pool.submit(() -> fixtures.inTenant(f.tenant, () -> {
                try {
                    int result = first.call();
                    firstRan.countDown();
                    if (!commit.await(60, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("never told to commit");
                    }
                    return result;
                } catch (Exception exception) {
                    throw new IllegalStateException(exception);
                } finally {
                    firstRan.countDown();
                }
            }));
            assertThat(firstRan.await(30, TimeUnit.SECONDS)).isTrue();
            Future<Integer> two = pool.submit(second);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!two.isDone() && lockWaits() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(two.isDone()).as("the second waits for the first to commit").isFalse();
            assertThat(lockWaits()).as("the second waits for a database lock").isPositive();
            commit.countDown();
            int firstResult = one.get(30, TimeUnit.SECONDS);
            return List.of(firstResult, two.get(30, TimeUnit.SECONDS));
        } finally {
            commit.countDown();
            pool.shutdownNow();
        }
    }

    private int lockWaits() {
        return jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database() "
                + "and wait_event_type = 'Lock'", Integer.class);
    }

    private static int code(ResultActions result) {
        return result.andReturn().getResponse().getStatus();
    }

    private ResultActions decide(Member decider, UUID roundId, String decision, String reason, String key)
            throws Exception {
        long version = fixtures.inTenant(decider.tenant(), () -> jdbc.queryForObject(
                "select version from approval_round where id = ?", Long.class, roundId));
        return perform(post("/api/v1/approvals/{id}/decisions", roundId).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"" + decision + "\",\"expectedVersion\":" + version + ",\"reason\":"
                        + (reason == null ? "null" : "\"" + reason + "\"") + "}"), decider);
    }

    /** An available CONTRACT file uploaded by the member. */
    private UUID document(Member member) throws Exception {
        JsonNode begun = read(perform(post("/api/v1/uploads").contentType(MediaType.APPLICATION_JSON)
                .content(fixtures.json(Map.of("purpose", "CONTRACT", "contentType", "application/pdf",
                        "size", PDF.length))), member).andExpect(status().isCreated()));
        mvc.perform(put(URI.create(begun.get("upload").get("url").asString()))
                .contentType(MediaType.APPLICATION_PDF).content(PDF)).andExpect(status().isNoContent());
        UUID fileId = UUID.fromString(begun.get("fileId").asString());
        perform(post("/api/v1/uploads/{id}/complete", fileId), member).andExpect(jsonPath("$.status").value("AVAILABLE"));
        return fileId;
    }

    private long requestVersion(Fixture f, UUID requestId) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select version from purchase_request where id = ?", Long.class, requestId));
    }

    private long orderVersion(Fixture f, UUID orderId) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select version from purchase_order where id = ?", Long.class, orderId));
    }

    private UUID orderRound(Fixture f, UUID orderId, int revision) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select approval_round_id from purchase_order_revision where order_id = ? and revision = ?",
                UUID.class, orderId, revision));
    }

    private UUID receiptRound(Fixture f, UUID receiptId) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForObject(
                "select approval_round_id from goods_receipt where id = ?", UUID.class, receiptId));
    }

    private List<String> audit(Fixture f, String resourceType, UUID resourceId) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForList(
                "select action from audit_log where resource_type = ? and resource_id = ? order by chain_position",
                String.class, resourceType, resourceId));
    }

    private List<String> events(Fixture f, String field, UUID id) {
        return fixtures.inTenant(f.tenant, () -> jdbc.queryForList(
                "select event_type from outbox where payload->>? = ? order by created_at, id",
                String.class, field, id.toString()));
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, Member member) throws Exception {
        return mvc.perform(request.with(fixtures.as(member)));
    }

    private JsonNode read(ResultActions result) throws Exception {
        return fixtures.read(result.andReturn().getResponse().getContentAsString());
    }

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").asString());
    }
}
