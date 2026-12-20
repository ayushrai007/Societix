package com.societix.governance.internal;

import com.societix.governance.domain.CommitteeHandover;
import com.societix.governance.domain.CommitteeTerm;
import com.societix.helpdesk.tickets.OpenTicket;
import com.societix.helpdesk.tickets.OpenTickets;
import com.societix.treasury.handover.TreasuryHandoverRecords;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds the handover pack document from the society's current records.
 *
 * <p>The pack identifies people by membership id only: it carries no phone numbers, names or full
 * bank account numbers, and leaves ticket descriptions in the ticket itself. Financial statements are
 * referenced by the existing treasury report endpoints for the outgoing term, not copied, so the
 * incoming committee always reads them live from the ledger.
 */
@Component
class HandoverPackAssembler {

    static final String SCHEMA = "societix.committee-handover-pack/v1";

    private final TreasuryHandoverRecords treasury;
    private final OpenTickets tickets;
    private final JsonMapper jsonMapper;

    HandoverPackAssembler(TreasuryHandoverRecords treasury, OpenTickets tickets, JsonMapper jsonMapper) {
        this.treasury = treasury;
        this.tickets = tickets;
        this.jsonMapper = jsonMapper;
    }

    JsonNode assemble(
            UUID societyId,
            CommitteeHandover handover,
            CommitteeTerm outgoing,
            CommitteeTerm incoming,
            int version,
            UUID generatedBy,
            Instant generatedAt) {
        Map<UUID, Set<UUID>> plan = handover.signatoryPlan().stream()
                .collect(Collectors.toMap(
                        CommitteeHandover.SignatoryPlan::bankAccountId,
                        CommitteeHandover.SignatoryPlan::signatoryMembershipIds));
        List<TreasuryHandoverRecords.ContractRecord> contracts = treasury.contracts(societyId);
        LocalDate generatedOn = LocalDate.ofInstant(generatedAt, ZoneOffset.UTC);
        List<BankAccountSection> bankAccounts = treasury.bankAccounts(societyId, generatedOn).stream()
                .map(account -> new BankAccountSection(
                        account.bankAccountId(),
                        account.accountLabel(),
                        account.bankName(),
                        account.ifsc(),
                        account.accountNumberLast4(),
                        account.currentSignatories(),
                        account.scheduledSignatories(),
                        plan.containsKey(account.bankAccountId())
                                ? plan.get(account.bankAccountId()).stream().sorted().toList()
                                : null))
                .toList();
        List<TicketSection> openTickets = tickets.allOpen().stream().map(TicketSection::from).toList();
        List<TreasuryHandoverRecords.OpenPayoutRecord> openPayouts = treasury.openPayouts(societyId);

        Pack pack = new Pack(
                SCHEMA,
                handover.id(),
                version,
                generatedBy,
                generatedAt,
                new Committees(TermSection.from(outgoing), TermSection.from(incoming)),
                contracts,
                bankAccounts,
                openTickets,
                new OpenPayoutSnapshot(generatedAt, openPayouts),
                FinancialReportLinks.forPeriod(outgoing.startsOn(), generatedOn),
                new Summary(
                        contracts.size(),
                        contracts.stream().mapToLong(TreasuryHandoverRecords.ContractRecord::contractValueMinor).sum(),
                        bankAccounts.size(),
                        openTickets.size(),
                        openPayouts.size(),
                        openPayouts.stream().mapToLong(TreasuryHandoverRecords.OpenPayoutRecord::netAmountMinor).sum()));
        return jsonMapper.valueToTree(pack);
    }

    record Pack(
            String schema,
            UUID handoverId,
            int version,
            UUID generatedByMembershipId,
            Instant generatedAt,
            Committees committee,
            List<TreasuryHandoverRecords.ContractRecord> vendorContracts,
            List<BankAccountSection> bankAccounts,
            List<TicketSection> openTickets,
            OpenPayoutSnapshot openPayouts,
            FinancialReportLinks financialReportLinks,
            Summary summary) {}

    record Committees(TermSection outgoing, TermSection incoming) {}

    record TermSection(
            UUID termId, String status, LocalDate electedOn, LocalDate startsOn, LocalDate endsOn, List<SeatSection> seats) {

        static TermSection from(CommitteeTerm term) {
            return new TermSection(
                    term.id(),
                    term.status().name(),
                    term.electedOn(),
                    term.startsOn(),
                    term.endsOn(),
                    term.seats().stream().map(seat -> new SeatSection(seat.membershipId(), seat.role().name())).toList());
        }
    }

    record SeatSection(UUID membershipId, String role) {}

    /**
     * A bank account with its current signatories and, if the handover changes them, the signatories
     * it will install ({@code null} when the handover leaves the account unchanged).
     */
    record BankAccountSection(
            UUID bankAccountId,
            String accountLabel,
            String bankName,
            String ifsc,
            String accountNumberLast4,
            List<TreasuryHandoverRecords.SignatoryRecord> currentSignatories,
            List<TreasuryHandoverRecords.SignatoryRecord> scheduledSignatories,
            List<UUID> plannedSignatoryMembershipIds) {}

    record OpenPayoutSnapshot(Instant snapshotAt, List<TreasuryHandoverRecords.OpenPayoutRecord> items) {
        OpenPayoutSnapshot {
            items = List.copyOf(items);
        }
    }

    record TicketSection(
            UUID ticketId,
            String title,
            String category,
            String status,
            UUID raisedByMembershipId,
            UUID assigneeMembershipId,
            Instant createdAt,
            Instant updatedAt) {

        static TicketSection from(OpenTicket ticket) {
            return new TicketSection(
                    ticket.ticketId(),
                    ticket.title(),
                    ticket.category(),
                    ticket.status(),
                    ticket.raisedByMembershipId(),
                    ticket.assigneeMembershipId(),
                    ticket.createdAt(),
                    ticket.updatedAt());
        }
    }

    /** Pointers to the SOC-105 statements covering the outgoing committee's term. */
    record FinancialReportLinks(
            String kind, LocalDate from, LocalDate to, String trialBalance, String profitAndLoss, String balanceSheet) {

        static FinancialReportLinks forPeriod(LocalDate from, LocalDate to) {
            LocalDate start = from.isAfter(to) ? to : from;
            String range = "?from=" + start + "&to=" + to;
            return new FinancialReportLinks(
                    "live-report-link",
                    start,
                    to,
                    "/api/v1/ledger/trial-balance" + range,
                    "/api/v1/ledger/reports/pnl" + range,
                    "/api/v1/ledger/reports/balance-sheet" + range);
        }
    }

    record Summary(
            int vendorContractCount,
            long vendorContractValueMinor,
            int bankAccountCount,
            int openTicketCount,
            int openPayoutCount,
            long openPayoutsNetMinor) {}
}
