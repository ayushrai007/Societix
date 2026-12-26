package com.societix.platform.reports;

import com.societix.platform.identity.domain.Role;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * One report that can be run in the background (SOC-25). The owning module publishes a bean of this
 * type; the report is then available at {@code POST /api/v1/report-runs} under {@link #type()}.
 * Every report listed here must also be in docs/api/reports.md.
 */
public interface ReportDefinition {

    /** The stable name callers use, such as {@code GENERAL_LEDGER}. */
    String type();

    /** The name printed in the file. */
    String title();

    /** The roles that may run and download this report. */
    Set<Role> roles();

    /**
     * Checks the parameters a caller sent and returns them in a fixed form, which is stored with the
     * run and never changes.
     *
     * @throws com.societix.platform.BadRequestException when a parameter is missing, unknown or malformed
     */
    Map<String, String> parameters(Map<String, String> given);

    /**
     * Reads the report. It is called inside one read-only snapshot of the society's data, so every
     * row is as of the same moment.
     *
     * @throws com.societix.platform.BadRequestException when the stored parameters cannot be run, for
     *     example a range that is too long
     */
    ReportTable produce(UUID tenantId, Map<String, String> parameters);
}
