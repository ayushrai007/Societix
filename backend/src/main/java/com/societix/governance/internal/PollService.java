package com.societix.governance.internal;

import com.societix.governance.data.PollRepository;
import com.societix.governance.domain.Poll;
import com.societix.governance.domain.PollException;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Non-binding polls (SOC-167). The committee creates a poll; members in its audience respond once
 * each, or once per unit. Results follow the poll's visibility rule. A poll never uses the ballot,
 * quorum or tally machinery of resolutions (SOC-162) and can never become one.
 */
@Service
public class PollService {

    /** Every society so far keeps its calendar in Asia/Kolkata. */
    private static final ZoneId SOCIETY_ZONE = ZoneId.of("Asia/Kolkata");

    private final TenantSql tenantSql;
    private final PollRepository polls;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    public PollService(TenantSql tenantSql, PollRepository polls, OutboxWriter outbox, JsonMapper jsonMapper) {
        this.tenantSql = tenantSql;
        this.polls = polls;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    public record PollDetails(
            String question,
            List<String> options,
            Poll.Audience audience,
            Poll.RespondentUnit oneResponsePer,
            Instant opensAt,
            Instant closesAt,
            Poll.ResultsVisibility resultsVisibility) {}

    @Transactional
    public Poll create(UUID tenantId, UUID actorId, String idempotencyKey, PollDetails details) {
        tenantSql.setTenant(tenantId);
        String key = key(idempotencyKey);
        var existing = polls.findByIdempotencyKey(key);
        if (existing.isPresent()) {
            return matching(existing.get(), actorId, details);
        }
        List<String> options = details.options().stream().map(String::trim).toList();
        if (options.size() < 2 || options.size() > 10) {
            throw PollException.invalid("A poll needs between 2 and 10 options");
        }
        if (options.stream().anyMatch(option -> option.isEmpty() || option.length() > 100)
                || new HashSet<>(options.stream().map(String::toLowerCase).toList()).size() != options.size()) {
            throw PollException.invalid("Options must be distinct and between 1 and 100 characters");
        }
        Instant now = Instant.now();
        Instant opensAt = details.opensAt() != null ? details.opensAt() : now;
        if (!details.closesAt().isAfter(opensAt) || !details.closesAt().isAfter(now)) {
            throw PollException.invalid("closesAt must be after opensAt and in the future");
        }
        Poll poll = new Poll(UUID.randomUUID(), tenantId, details.question().trim(), options, details.audience(),
                details.oneResponsePer(), opensAt, details.closesAt(), details.resultsVisibility(), Poll.Status.OPEN,
                actorId, null, null, key, now, 0);
        if (!polls.insert(poll)) {
            return matching(polls.findByIdempotencyKey(key).orElseThrow(PollException::idempotencyConflict), actorId,
                    details);
        }
        outbox.append(new OutboxEvent(tenantId, GovernanceEventTypes.POLL_CREATED, jsonMapper.createObjectNode()
                .put("pollId", poll.id().toString())
                .put("binding", false)
                .put("audience", poll.audience().name())
                .put("opensAt", poll.opensAt().toString())
                .put("closesAt", poll.closesAt().toString())));
        return poll;
    }

    @Transactional
    public Poll close(UUID tenantId, UUID actorId, UUID pollId, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        Poll current = polls.findForUpdate(pollId).orElseThrow(PollException::notFound);
        if (current.status() == Poll.Status.CLOSED) {
            return current;
        }
        if (current.version() != expectedVersion) {
            throw PollException.staleVersion(current.version());
        }
        polls.close(pollId, actorId, Instant.now());
        outbox.append(new OutboxEvent(tenantId, GovernanceEventTypes.POLL_CLOSED, jsonMapper.createObjectNode()
                .put("pollId", pollId.toString())
                .put("binding", false)));
        return polls.find(pollId).orElseThrow();
    }

    @Transactional(readOnly = true)
    public Poll get(UUID tenantId, UUID pollId) {
        tenantSql.setTenant(tenantId);
        return polls.find(pollId).orElseThrow(PollException::notFound);
    }

    @Transactional(readOnly = true)
    public List<Poll> page(UUID tenantId, int page, int size) {
        tenantSql.setTenant(tenantId);
        return polls.page(page * size, size);
    }

    /**
     * Records the user's one response. A unit poll names the unit the user answers for; the user must
     * own it, live in it, or either, as the poll's audience says.
     */
    @Transactional
    public void respond(UUID tenantId, UUID identityId, UUID pollId, int option, UUID unitId) {
        tenantSql.setTenant(tenantId);
        Poll poll = polls.find(pollId).orElseThrow(PollException::notFound);
        Instant now = Instant.now();
        if (!poll.acceptsResponsesAt(now)) {
            throw PollException.invalidTransition("The poll is not open for responses");
        }
        if (option < 0 || option >= poll.options().size()) {
            throw PollException.invalid("option must name one of the poll's options, counting from 0");
        }
        UUID membership = polls.approvedMembership(identityId)
                .orElseThrow(() -> PollException.forbidden("Only an approved member of the society can respond"));
        String respondentKey = respondentKey(poll, membership, unitId);
        boolean recorded;
        try {
            recorded = polls.respond(tenantId, pollId, respondentKey, option, membership, unitId, now);
        } catch (DataIntegrityViolationException exception) {
            throw PollException.invalidTransition("The poll is not open for responses");
        }
        if (!recorded) {
            throw PollException.alreadyResponded();
        }
    }

    /** The response the user, or the unit the user answers for, gave. */
    @Transactional(readOnly = true)
    public PollRepository.Mine myResponse(UUID tenantId, UUID identityId, UUID pollId, UUID unitId) {
        tenantSql.setTenant(tenantId);
        Poll poll = polls.find(pollId).orElseThrow(PollException::notFound);
        UUID membership = polls.approvedMembership(identityId)
                .orElseThrow(() -> PollException.forbidden("Only an approved member of the society can respond"));
        return polls.response(pollId, respondentKey(poll, membership, unitId))
                .orElseThrow(PollException::responseNotFound);
    }

    private String respondentKey(Poll poll, UUID membership, UUID unitId) {
        String respondentKey;
        if (poll.oneResponsePer() == Poll.RespondentUnit.UNIT) {
            if (unitId == null) {
                throw PollException.invalid("unitId is required: this poll takes one response per unit");
            }
            if (!inAudience(poll.audience(), membership, unitId)) {
                throw PollException.forbidden("You cannot respond for this unit in this poll's audience");
            }
            respondentKey = "UNIT:" + unitId;
        } else {
            if (unitId != null) {
                throw PollException.invalid("unitId is only for polls that take one response per unit");
            }
            if (poll.audience() != Poll.Audience.MEMBERS && !inAudience(poll.audience(), membership, null)) {
                throw PollException.forbidden("This poll is for " + poll.audience().name().toLowerCase());
            }
            respondentKey = "MEMBER:" + membership;
        }
        return respondentKey;
    }

    public record Results(Poll poll, long[] counts, long total) {}

    /** Counts per option, when the poll's visibility rule lets this reader see them. */
    @Transactional(readOnly = true)
    public Results results(UUID tenantId, UUID pollId, boolean committee) {
        tenantSql.setTenant(tenantId);
        Poll poll = polls.find(pollId).orElseThrow(PollException::notFound);
        boolean visible = switch (poll.resultsVisibility()) {
            case LIVE -> true;
            case AFTER_CLOSE -> poll.closedAt(Instant.now());
            case COMMITTEE_ONLY -> committee;
        };
        if (!visible) {
            throw PollException.forbidden(poll.resultsVisibility() == Poll.ResultsVisibility.AFTER_CLOSE
                    ? "Results are shown once the poll closes" : "Results of this poll are for the committee only");
        }
        long[] counts = polls.counts(pollId, poll.options().size());
        long total = 0;
        for (long count : counts) {
            total += count;
        }
        return new Results(poll, counts, total);
    }

    private boolean inAudience(Poll.Audience audience, UUID membership, UUID unitId) {
        LocalDate today = LocalDate.now(SOCIETY_ZONE);
        return switch (audience) {
            case OWNERS -> polls.owns(membership, unitId, today);
            case RESIDENTS -> polls.resides(membership, unitId);
            case MEMBERS -> polls.owns(membership, unitId, today) || polls.resides(membership, unitId);
        };
    }

    private Poll matching(Poll existing, UUID actorId, PollDetails details) {
        boolean same = existing.createdBy().equals(actorId)
                && existing.question().equals(details.question().trim())
                && existing.options().equals(details.options().stream().map(String::trim).toList())
                && existing.audience() == details.audience()
                && existing.oneResponsePer() == details.oneResponsePer()
                && existing.resultsVisibility() == details.resultsVisibility()
                && (details.opensAt() == null || existing.opensAt().equals(details.opensAt()));
        if (!same) {
            throw PollException.idempotencyConflict();
        }
        return existing;
    }

    private static String key(String value) {
        if (value == null || value.isBlank() || value.length() > 200) {
            throw PollException.invalid("Idempotency-Key must contain between 1 and 200 characters");
        }
        return value.trim();
    }
}
