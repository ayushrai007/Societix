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
 * order; an approved request with a live order cannot be cancelled; idempotency and tenancy.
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
