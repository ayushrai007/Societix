package com.societix.governance.internal;

import com.societix.governance.domain.CommitteeHandover;
import com.societix.governance.domain.CommitteeTerm;
import com.societix.governance.domain.DeliveryProof;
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
    private final MeetingNoticeService meetingNotices;
    private final JsonMapper jsonMapper;

    HandoverPackAssembler(
            TreasuryHandoverRecords treasury,
            OpenTickets tickets,
            MeetingNoticeService meetingNotices,
            JsonMapper jsonMapper) {
        this.treasury = treasury;
        this.tickets = tickets;
        this.meetingNotices = meetingNotices;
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
        LocalDate termStart = outgoing.startsOn().isAfter(generatedOn) ? generatedOn : outgoing.startsOn();
        List<MeetingNoticeSection> notices = meetingNotices
                .handoverNotices(societyId, termStart.atStartOfDay(ZoneOffset.UTC).toInstant())
                .stream()
                .map(MeetingNoticeSection::from)
                .toList();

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
                new MeetingNotices(generatedAt, termStart, notices),
                FinancialReportLinks.forPeriod(outgoing.startsOn(), generatedOn),
                new Summary(
                        contracts.size(),
                        contracts.stream().mapToLong(TreasuryHandoverRecords.ContractRecord::contractValueMinor).sum(),
                        bankAccounts.size(),
                        openTickets.size(),
                        openPayouts.size(),
                        openPayouts.stream().mapToLong(TreasuryHandoverRecords.OpenPayoutRecord::netAmountMinor).sum(),
                        notices.size()));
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
            MeetingNotices meetingNotices,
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

    /**
     * The general meeting notices (AGM and EGM) issued from the start of the outgoing term, each with its
     * delivery totals and every recipient's proof as it stood at {@code snapshotAt}. Delivery can still
     * progress after the pack is generated, so {@code proofLink} points to the live proof with SOC-31's
     * full attempt history.
     */
    record MeetingNotices(Instant snapshotAt, LocalDate issuedSince, List<MeetingNoticeSection> items) {
        MeetingNotices {
            items = List.copyOf(items);
        }
    }

    record MeetingNoticeSection(
            UUID meetingId,
            String meetingType,
            String meetingTitle,
            String venue,
            Instant scheduledAt,
            UUID noticeId,
            Instant issuedAt,
            int requiredNoticeDays,
            int recipientCount,
            Map<DeliveryProof.DeliveryOutcome, Integer> delivery,
            List<NoticeRecipientSection> recipients,
            String proofLink) {

        static MeetingNoticeSection from(MeetingNoticeService.HandoverNotice handover) {
            return new MeetingNoticeSection(
                    handover.meeting().id(),
                    handover.meeting().type().name(),
                    handover.meeting().title(),
                    handover.meeting().venue(),
                    handover.meeting().scheduledAt(),
                    handover.notice().id(),
                    handover.notice().issuedAt(),
                    handover.notice().requiredNoticeDays(),
                    handover.notice().recipientCount(),
                    handover.summary(),
                    handover.recipients().stream()
                            .map(proof -> NoticeRecipientSection.from(
                                    proof, handover.recipientMemberships().get(proof.recipient().residentId())))
                            .toList(),
                    "/api/v1/meetings/" + handover.meeting().id() + "/notices/proof");
        }
    }

    /**
     * One recipient's delivery proof, identified by society membership. {@code membershipId} is
     * {@code null} only if the resident no longer has any membership in the society.
     */
    record NoticeRecipientSection(
            UUID membershipId,
            String preferredChannel,
            String firstChannel,
            String outcome,
            String deliveredChannel,
            Instant deliveredAt,
            int attemptCount) {

        static NoticeRecipientSection from(MeetingNoticeService.RecipientProof proof, UUID membershipId) {
            return new NoticeRecipientSection(
                    membershipId,
                    proof.recipient().preferredChannel(),
                    proof.recipient().firstChannel(),
                    proof.proof().outcome().name(),
                    proof.proof().channel(),
                    proof.proof().at(),
                    proof.proof().attempts().size());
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
            long openPayoutsNetMinor,
            int meetingNoticeCount) {}
}
