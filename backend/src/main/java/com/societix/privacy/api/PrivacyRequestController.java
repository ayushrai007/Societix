package com.societix.privacy.api;

import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.web.ExpectedVersion;
import com.societix.privacy.internal.DataRights;
import com.societix.privacy.internal.DataRights.Decision;
import com.societix.privacy.internal.DataRights.GrievanceContact;
import com.societix.privacy.internal.DataRights.Kind;
import com.societix.privacy.internal.DataRights.Request;
import com.societix.privacy.internal.DataRights.Status;
import com.societix.privacy.internal.Erasure;
import com.societix.privacy.internal.Erasure.DeletionRecord;
import com.societix.privacy.internal.Erasure.Replayed;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Privacy requests (SOC-143): a member's own requests under {@code /me/privacy}, the grievance
 * officer's view under {@code /privacy}, and the operator's deletion records under
 * {@code /platform/privacy}.
 */
@RestController
@RequestMapping("/api/v1")
public class PrivacyRequestController {

    private static final String MINE = "/me/privacy/requests";
    private static final String ALL = "/privacy/requests";
    private static final String RECORDS = "/platform/privacy/deletion-records";
    /** Every member of a society. */
    private static final String MEMBERS = "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER',"
            + " 'FACILITY_MANAGER', 'AUDITOR', 'ACCOUNTANT', 'OWNER', 'TENANT', 'GUARD')";
    /** The grievance officer is the Secretary (decided 27 Dec 2026); the Auditor may read. */
    private static final String OFFICER = "hasRole('SECRETARY')";
    private static final String OFFICER_OR_AUDITOR = "hasAnyRole('SECRETARY', 'AUDITOR')";
    private static final String OPERATOR = "hasRole('PLATFORM_ADMIN')";

    private final DataRights rights;
    private final Erasure erasure;
    private final IdempotentCommands idempotent;

    public PrivacyRequestController(DataRights rights, Erasure erasure, IdempotentCommands idempotent) {
        this.rights = rights;
        this.erasure = erasure;
        this.idempotent = idempotent;
    }

    @PostMapping(MINE)
    @PreAuthorize(MEMBERS)
    public ResponseEntity<Request> submit(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody NewRequest request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = actor(jwt);
        return idempotent.run(tenant, "POST /api/v1/me/privacy/requests", idempotencyKey, List.of(actor, request),
                Request.class, () -> {
                    Request created = rights.submit(tenant, actor, request.kind(), request.details());
                    return ResponseEntity.created(URI.create("/api/v1" + MINE + "/" + created.id())).body(created);
                });
    }

    @GetMapping(MINE)
    @PreAuthorize(MEMBERS)
    public CursorPage<Request> mine(@AuthenticationPrincipal Jwt jwt) {
        return new CursorPage<>(rights.mine(RequestTenantContext.require(), actor(jwt)), null);
    }

    @GetMapping(MINE + "/{requestId}")
    @PreAuthorize(MEMBERS)
    public Request mine(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID requestId) {
        return rights.mine(RequestTenantContext.require(), actor(jwt), requestId);
    }

    /** Who answers privacy requests in this society, how to reach them and by when. */
    @GetMapping("/privacy/grievance-contact")
    @PreAuthorize(MEMBERS)
    public GrievanceContact grievanceContact() {
        return rights.grievanceContact(RequestTenantContext.require());
    }

    /** Every request of the society, the one due first at the top. */
    @GetMapping(ALL)
    @PreAuthorize(OFFICER_OR_AUDITOR)
    public CursorPage<Request> requests(@RequestParam(required = false) Status status,
            @RequestParam(required = false) Kind kind, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return rights.page(RequestTenantContext.require(), status, kind, Cursors.decode(cursor), Cursors.limit(limit));
    }

    @GetMapping(ALL + "/{requestId}")
    @PreAuthorize(OFFICER_OR_AUDITOR)
    public Request request(@PathVariable UUID requestId) {
        return rights.get(RequestTenantContext.require(), requestId);
    }

    @PostMapping(ALL + "/{requestId}/decision")
    @PreAuthorize(OFFICER)
    public Request decide(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID requestId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch, @Valid @RequestBody Answer answer) {
        return rights.decide(RequestTenantContext.require(), actor(jwt), requestId,
                ExpectedVersion.of(answer.expectedVersion(), ifMatch), answer.decision(), answer.outcome());
    }

    /** Deletion records of every society, oldest first, for the copy kept outside the database. */
    @GetMapping(RECORDS)
    @PreAuthorize(OPERATOR)
    public RecordPage deletionRecords(@RequestParam(required = false) Long after,
            @RequestParam(required = false) Integer limit) {
        int size = limit == null ? 200 : Math.clamp(limit, 1, 500);
        List<DeletionRecord> records = erasure.export(after, size);
        return new RecordPage(records, records.size() < size ? null : records.getLast().seq());
    }

    /** Applies deletion records again after a restore. Safe to repeat. */
    @PostMapping(RECORDS + "/replay")
    @PreAuthorize(OPERATOR)
    public ReplayResult replay(@Valid @RequestBody Replay replay) {
        Map<Replayed, Integer> counts = new EnumMap<>(Replayed.class);
        for (ReplayedRecord deletion : replay.records()) {
            counts.merge(erasure.replay(new DeletionRecord(null, deletion.tenantId(), deletion.id(),
                    deletion.requestId(), deletion.membershipId(), deletion.identityId(), deletion.identityErased(),
                    deletion.erasedAt())), 1, Integer::sum);
        }
        return new ReplayResult(counts.getOrDefault(Replayed.APPLIED, 0),
                counts.getOrDefault(Replayed.ALREADY_RECORDED, 0),
                counts.getOrDefault(Replayed.MEMBERSHIP_NOT_FOUND, 0));
    }

    private static UUID actor(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("userId"));
    }

    public record NewRequest(@NotNull Kind kind, @Size(max = 2000) String details) {}

    public record Answer(@PositiveOrZero Long expectedVersion, @NotNull Decision decision,
                         @Size(max = 2000) String outcome) {}

    /** {@code nextAfter} is the {@code after} value of the next page, or null on the last page. */
    public record RecordPage(List<DeletionRecord> items, Long nextAfter) {}

    public record Replay(@NotEmpty @Size(max = 500) List<@NotNull @Valid ReplayedRecord> records) {}

    public record ReplayedRecord(@NotNull UUID tenantId, @NotNull UUID id, @NotNull UUID requestId,
                                 @NotNull UUID membershipId, @NotNull UUID identityId,
                                 @NotNull Boolean identityErased, @NotNull Instant erasedAt) {}

    public record ReplayResult(int applied, int alreadyRecorded, int membershipNotFound) {}
}
