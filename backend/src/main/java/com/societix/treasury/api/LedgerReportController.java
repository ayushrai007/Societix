package com.societix.treasury.api;

import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.domain.LedgerReports;
import com.societix.treasury.internal.LedgerReportService;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * SOC-110 ledger reports, read-only, in the request's verified society. See docs/api/reports.md. An
 * ACCOUNTANT reads every report, as they read the financial statements; reading never approves.
 */
@RestController
@RequestMapping("/api/v1/ledger/reports")
public class LedgerReportController {

    private static final String COMMITTEE_READERS =
            "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
                    + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
                    + "T(com.societix.platform.identity.domain.Role).AUDITOR.name(), "
                    + "T(com.societix.platform.identity.domain.Role).ACCOUNTANT.name())";
    private static final String TAX_READERS =
            "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
                    + "T(com.societix.platform.identity.domain.Role).AUDITOR.name(), "
                    + "T(com.societix.platform.identity.domain.Role).ACCOUNTANT.name())";

    private final LedgerReportService reports;

    public LedgerReportController(LedgerReportService reports) {
        this.reports = reports;
    }

    @GetMapping("/general-ledger")
    @PreAuthorize(COMMITTEE_READERS)
    public LedgerReports.GeneralLedger generalLedger(
            @RequestParam String accountCode,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "100") int size) {
        return reports.generalLedger(RequestTenantContext.require(), accountCode, from, to, cursor, size);
    }

    @GetMapping("/cash-book")
    @PreAuthorize(COMMITTEE_READERS)
    public LedgerReports.Book cashBook(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return reports.book(RequestTenantContext.require(), "CASH", from, to);
    }

    @GetMapping("/bank-book")
    @PreAuthorize(COMMITTEE_READERS)
    public LedgerReports.Book bankBook(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return reports.book(RequestTenantContext.require(), "BANK", from, to);
    }

    @GetMapping("/day-book")
    @PreAuthorize(COMMITTEE_READERS)
    public LedgerReports.DayBook dayBook(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return reports.dayBook(RequestTenantContext.require(), date);
    }

    @GetMapping("/tds-payable")
    @PreAuthorize(TAX_READERS)
    public LedgerReports.TdsPayable tdsPayable(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return reports.tdsPayable(RequestTenantContext.require(), from, to);
    }

    @GetMapping("/gst-summary")
    @PreAuthorize(TAX_READERS)
    public LedgerReports.GstSummary gstSummary(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return reports.gstSummary(RequestTenantContext.require(), from, to);
    }
}
