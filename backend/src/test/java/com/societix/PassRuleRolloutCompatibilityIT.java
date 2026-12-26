package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.governance.domain.BallotCrypto;
import com.societix.platform.identity.domain.Role;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-162: V66 (pass rules and quorum) on a database where V56, an earlier release, already holds resolutions.
 *
 * <p>Before the application starts, {@link V56WithResolutions} migrates to V56, writes resolutions in two
 * societies with V56's own statements as the runtime role, and then migrates to the latest version as a
 * deployer that is neither a superuser nor {@code BYPASSRLS}. The tests then use the upgraded application.
 *
 * <p>Each society has three flats of weight 1, voted by its members 0 (the Secretary), 1 and 2.
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, PassRuleRolloutCompatibilityIT.V56WithResolutions.class})
class PassRuleRolloutCompatibilityIT {

    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String DEPLOYER = "societix_pass_rule_deployer";
    private static final List<String> MOTION = List.of("For", "Against", "Abstain");
    private static final List<String> COLOURS = List.of("Red", "Blue", "Green", "Grey", "White");
    private static final List<String> TEN = List.of("One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight",
            "Nine", "Ten");
    private static final String CLOSE_KEY = "closed-on-v56";

    private record Member(UUID membership, UUID identity, UUID unit, UUID line) {}

    private record Society(UUID id, UUID meeting, List<Member> members) {}

    private record Resolution(UUID id, String key) {}

    private static Society first;
    private static Society second;
    /** Closed and tallied on V56: a motion and a ten-option choice in one society, a four-option choice in the other. */
    private static Resolution closedMotion;
    private static Resolution closedTen;
    private static Resolution closedFour;
    /** Open on V56, with member 0's ballot already in the box. */
    private static Resolution openColours;
    private static Resolution openMotion;
    /** Open on V56 with no ballots: one whose window has ended, one for the database checks. */
    private static Resolution expired;
    private static Resolution guarded;
    private static byte[] closedMotionDigest;
    private static final Map<String, String> V56_COLUMNS = new LinkedHashMap<>();
    private static final Map<String, String> rowsOnV56 = new LinkedHashMap<>();
    private static final Map<String, String> rowsAfterUpgrade = new LinkedHashMap<>();

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired Flyway flyway;

    @Test
    void theUpgradeMarksEveryExistingResolutionAndChangesNothingElse() {
        assertThat(rowsOnV56).hasSize(5).doesNotContainValue(null);
        assertThat(V56_COLUMNS.get("governance_resolution")).contains("closes_at").doesNotContain("pass_rule");
        assertThat(rowsAfterUpgrade).as("every V56 column of every row, before and after").isEqualTo(rowsOnV56);

        JdbcTemplate owner = owner();
        assertThat(owner.queryForObject("SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE rolname = ?", Boolean.class,
                DEPLOYER)).as("the upgrade ran without a way round RLS").isFalse();
        assertThat(owner.queryForObject("""
                SELECT count(*) FROM governance_resolution
                WHERE id = ANY (?) AND before_pass_rules AND pass_rule IS NULL AND pass_base IS NULL
                  AND pass_numerator IS NULL AND pass_denominator IS NULL AND quorum_required IS NULL
                """, Integer.class, (Object) v56Resolutions())).isEqualTo(7);
        assertThat(owner.queryForObject("""
                SELECT count(*) FROM governance_resolution_tally WHERE resolution_id = ANY (?) AND outcome IS NULL
                """, Integer.class, (Object) new UUID[] {closedMotion.id, closedTen.id, closedFour.id})).isEqualTo(3);
        // Nothing was left lifted: RLS is forced and every trigger fires.
        for (String table : rowsOnV56.keySet()) {
            assertThat(owner.queryForObject("SELECT relrowsecurity AND relforcerowsecurity FROM pg_class WHERE oid = ?::regclass",
                    Boolean.class, table)).as("forced RLS on %s", table).isTrue();
            assertThat(owner.queryForObject("SELECT bool_and(tgenabled = 'O') FROM pg_trigger WHERE tgrelid = ?::regclass",
                    Boolean.class, table)).as("triggers on %s", table).isTrue();
        }
    }

    @Test
    void aResolutionClosedOnV56KeepsItsTotalsVerifiesAndHasNoOutcome() throws Exception {
        assertClosedOnV56(first, closedMotion, MOTION, 2, 1, 0);
        assertClosedOnV56(first, closedTen, TEN, 0, 0, 0, 1, 0, 0, 0, 0, 0, 2);
        assertClosedOnV56(second, closedFour, List.of("North", "South", "East", "West"), 0, 1, 0, 2);
        // Still each society's own.
        mvc.perform(get("/api/v1/resolutions/{id}/tally", closedFour.id).with(token(first, 0))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/resolutions/{id}", closedMotion.id).with(token(second, 0))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/meetings/{id}/resolutions", second.meeting).with(token(second, 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == '%s')].beforePassRules".formatted(closedFour.id)).value(true))
                .andExpect(jsonPath("$.items[?(@.id == '%s')].beforePassRules".formatted(openMotion.id)).value(true));
    }

    private void assertClosedOnV56(Society society, Resolution resolution, List<String> options, Integer... weights)
            throws Exception {
        assertPutBeforePassRules(society, resolution).andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.options").value(Matchers.contains(options.toArray())));
        assertTotalsOnly(mvc.perform(get("/api/v1/resolutions/{id}/tally", resolution.id).with(token(society, 1))), weights);
    }

    @Test
    void aResolutionLeftOpenByV56TakesBallotsAndClosesWithTotalsOnly() throws Exception {
        // Five options, which no new resolution may have. Member 0 voted for the last one on V56.
        assertPutBeforePassRules(first, openColours).andExpect(jsonPath("$.acceptingBallots").value(true))
                .andExpect(jsonPath("$.options.length()").value(5));
        cast(first, 0, openColours, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-CONFLICT-BALLOT"));
        close(first, openColours).andExpect(status().isConflict());
        cast(first, 1, openColours, 4).andExpect(status().isCreated());
        cast(first, 2, openColours, 1).andExpect(status().isCreated());
        assertTotalsOnly(close(first, openColours), 0, 1, 0, 0, 2);
        assertTotalsOnly(mvc.perform(get("/api/v1/resolutions/{id}/tally", openColours.id).with(token(first, 2))),
                0, 1, 0, 0, 2);
        mvc.perform(get("/api/v1/resolutions/{id}/ballots", openColours.id).with(token(first, 2)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(3));

        // Shaped like a motion and unanimous, but nobody chose its rule, so nothing says that it passed.
        cast(second, 1, openMotion, 0).andExpect(status().isCreated());
        cast(second, 2, openMotion, 0).andExpect(status().isCreated());
        assertTotalsOnly(close(second, openMotion), 3, 0, 0);
        assertPutBeforePassRules(second, openMotion).andExpect(jsonPath("$.status").value("CLOSED"));

        // The window ended before the upgrade and nobody voted.
        assertPutBeforePassRules(second, expired).andExpect(jsonPath("$.acceptingBallots").value(false));
        cast(second, 0, expired, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOC-409-INVALID-TRANSITION-BALLOT"));
        assertTotalsOnly(close(second, expired), 0, 0);
    }

    /** A close answered by V56 is stored without {@code result} or {@code outcomeMatches}; its retry still replays. */
    @Test
    void aCloseAnsweredByV56IsReplayedAfterTheUpgrade() throws Exception {
        mvc.perform(post("/api/v1/resolutions/{id}/close", closedMotion.id).with(token(first, 0))
                        .header("Idempotency-Key", CLOSE_KEY).header("If-Match", "\"0\""))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.tallyDigest").value(HEX.formatHex(closedMotionDigest)))
                .andExpect(jsonPath("$.result").value(Matchers.nullValue()))
                .andExpect(jsonPath("$.verification.outcomeMatches").value(Matchers.nullValue()))
                .andExpect(jsonPath("$.verification.verified").value(true));
        // Any other close of it returns the stored tally, re-checked now.
        assertTotalsOnly(close(first, closedMotion), 2, 1, 0);
    }

    @Test
    void everyNewResolutionStillNeedsARuleAndNothingCanJoinOrLeaveTheOldOnes() throws Exception {
        String closesAt = Instant.now().plus(Duration.ofDays(1)).toString();
        put(first, UUID.randomUUID().toString(), closesAt, "").andExpect(status().isBadRequest());
        // A key V56 used for a resolution cannot be taken over to give that resolution a rule.
        put(first, openColours.key, closesAt, ",\"passRule\":{\"type\":\"SIMPLE_MAJORITY\"}").andExpect(status().isConflict());
        put(first, "after-the-upgrade", closesAt, ",\"passRule\":{\"type\":\"SIMPLE_MAJORITY\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.beforePassRules").value(false))
                .andExpect(jsonPath("$.passRule.type").value("SIMPLE_MAJORITY"))
                .andExpect(jsonPath("$.quorumRequired").value(2));

        // The database says the same to the runtime role and to the owner, whose superuser passes RLS and grants.
        String columns = "INSERT INTO governance_resolution (id, tenant_id, meeting_id, title, body, options, opens_at, "
                + "closes_at, created_by, idempotency_key";
        String values = ") SELECT gen_random_uuid(), '" + first.id + "', '" + first.meeting + "', 'Late', '', '%s'::jsonb, now(), "
                + "now() + interval '1 day', '" + first.members.get(0).identity + "', gen_random_uuid()";
        Map<String, String> refused = new LinkedHashMap<>();
        refused.put(columns + ", before_pass_rules" + values.formatted("[\"A\",\"B\",\"C\",\"D\"]") + ", true",
                "only for resolutions put before V66");
        refused.put(columns + ", before_pass_rules, quorum_required" + values.formatted("[\"A\",\"B\"]") + ", true, 2",
                "only for resolutions put before V66");
        refused.put(columns + ", before_pass_rules" + values.formatted("[\"A\",\"B\"]") + ", NULL",
                "only for resolutions put before V66");
        // V56's own insert, from an instance not yet upgraded; then no rule, no quorum and too many options.
        refused.put(columns + values.formatted("[\"A\",\"B\"]"), "frozen quorum");
        refused.put(columns + ", quorum_required" + values.formatted("[\"A\",\"B\"]") + ", 2",
                "governance_resolution_pass_rule_shape");
        refused.put(columns + ", pass_rule, pass_base" + values.formatted("[\"A\",\"B\"]") + ", 'SIMPLE_MAJORITY', 'VOTES_CAST'",
                "frozen quorum");
        refused.put(columns + ", pass_rule, pass_base, quorum_required" + values.formatted("[\"A\",\"B\",\"C\",\"D\"]")
                + ", 'SIMPLE_MAJORITY', 'VOTES_CAST', 2", "governance_resolution_pass_rule_motion");
        refused.forEach((statement, reason) -> {
            assertThatThrownBy(() -> inSociety(jdbc, transactions, first.id, () -> jdbc.update(statement)))
                    .as("runtime role: %s", statement).hasStackTraceContaining(reason);
            assertThatThrownBy(() -> asOwner(first.id, owner -> owner.update(statement)))
                    .as("owner: %s", statement).hasStackTraceContaining(reason);
        });

        // An old resolution never gets a rule, a quorum or a new status as a resolution, not even while it closes,
        // and a new one is never made old.
        String closing = "UPDATE governance_resolution SET status = 'CLOSED', closed_at = now(), closed_by = created_by, ";
        for (String change : List.of(
                closing + "before_pass_rules = false WHERE id = '" + guarded.id + "'",
                closing + "before_pass_rules = false, pass_rule = 'SIMPLE_MAJORITY', pass_base = 'VOTES_CAST', "
                        + "quorum_required = 2 WHERE id = '" + guarded.id + "'",
                closing + "pass_rule = 'SIMPLE_MAJORITY', pass_base = 'VOTES_CAST' WHERE id = '" + guarded.id + "'",
                closing + "quorum_required = 2 WHERE id = '" + guarded.id + "'",
                closing + "before_pass_rules = true, pass_rule = NULL, pass_base = NULL, quorum_required = NULL "
                        + "WHERE idempotency_key = 'after-the-upgrade'")) {
            assertThatThrownBy(() -> asOwner(first.id, owner -> owner.update(change))).as(change)
                    .isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> inSociety(jdbc, transactions, first.id, () -> jdbc.update(change))).as(change)
                    .hasStackTraceContaining("permission denied");
        }

        // An old resolution's tally takes no outcome; a new one's takes none but the right one.
        for (String outcome : List.of("'PASSED'", "'FAILED'")) {
            assertThatThrownBy(() -> closeAndTally("id = '" + guarded.id + "'", outcome)).as("old, %s", outcome)
                    .hasStackTraceContaining("totals but no outcome");
        }
        closeAndTally("id = '" + guarded.id + "'", "NULL");
        String fresh = "idempotency_key = 'after-the-upgrade'";
        for (String outcome : List.of("NULL", "'PASSED'")) {
            assertThatThrownBy(() -> closeAndTally(fresh, outcome)).as("new, %s", outcome)
                    .hasStackTraceContaining("is not what the resolution's pass rule and quorum give");
        }
        closeAndTally(fresh, "'FAILED'");
    }

    /** Closes a two- or three-option resolution nobody voted on and writes its tally, then rolls both back. */
    private void closeAndTally(String which, String outcome) {
        transactions.executeWithoutResult(status -> {
            status.setRollbackOnly();
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, first.id.toString());
            assertThat(jdbc.update("UPDATE governance_resolution SET status = 'CLOSED', closed_at = now(), "
                    + "closed_by = created_by WHERE " + which)).isEqualTo(1);
            jdbc.update("INSERT INTO governance_resolution_tally (tenant_id, resolution_id, roll_weight, ballot_count, "
                    + "ballot_weight, participation_count, participation_weight, option_weights, option_ballots, merkle_root, "
                    + "tally_digest, audit_operation_id, tallied_by, outcome) SELECT tenant_id, id, 3, 0, 0, 0, 0, z.zeros, "
                    + "z.zeros, sha256(''), sha256(''), gen_random_uuid(), created_by, " + outcome
                    + " FROM governance_resolution, LATERAL (SELECT jsonb_agg(0) AS zeros FROM jsonb_array_elements(options)) z"
                    + " WHERE " + which);
        });
    }

    // --- the upgraded API ---------------------------------------------------------------------------

    private ResultActions assertPutBeforePassRules(Society society, Resolution resolution) throws Exception {
        return mvc.perform(get("/api/v1/resolutions/{id}", resolution.id).with(token(society, 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.beforePassRules").value(true))
                .andExpect(jsonPath("$.passRule").value(Matchers.nullValue()))
                .andExpect(jsonPath("$.quorumRequired").value(Matchers.nullValue()));
    }

    private static void assertTotalsOnly(ResultActions tally, Integer... weights) throws Exception {
        tally.andExpect(status().isOk())
                .andExpect(jsonPath("$.options[*].weight").value(Matchers.contains(weights)))
                .andExpect(jsonPath("$.options[*].ballots").value(Matchers.contains(weights)))
                .andExpect(jsonPath("$.rollWeight").value(3))
                .andExpect(jsonPath("$.result").value(Matchers.nullValue()))
                .andExpect(jsonPath("$.verification.ballotsMatchCommitments").value(true))
                .andExpect(jsonPath("$.verification.totalsMatch").value(true))
                .andExpect(jsonPath("$.verification.merkleRootMatches").value(true))
                .andExpect(jsonPath("$.verification.digestMatches").value(true))
                .andExpect(jsonPath("$.verification.outcomeMatches").value(Matchers.nullValue()))
                .andExpect(jsonPath("$.verification.inAuditChain").value(true))
                .andExpect(jsonPath("$.verification.verified").value(true));
    }

    private ResultActions put(Society society, String key, String closesAt, String passRule) throws Exception {
        return mvc.perform(post("/api/v1/meetings/{id}/resolutions", society.meeting).with(token(society, 0))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content("""
                        {"title":"Put after the upgrade","options":["For","Against"],"closesAt":"%s"%s}
                        """.formatted(closesAt, passRule)));
    }

    private ResultActions cast(Society society, int member, Resolution resolution, int option) throws Exception {
        byte[] nonce = nonce();
        return mvc.perform(post("/api/v1/resolutions/{id}/ballots", resolution.id).with(token(society, member))
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON).content("""
                        {"option":%d,"nonce":"%s","commitment":"%s"}
                        """.formatted(option, HEX.formatHex(nonce),
                        HEX.formatHex(BallotCrypto.commitment(resolution.id, option, nonce)))));
    }

    private ResultActions close(Society society, Resolution resolution) throws Exception {
        return mvc.perform(post("/api/v1/resolutions/{id}/close", resolution.id).with(token(society, 0))
                .header("Idempotency-Key", UUID.randomUUID().toString()).header("If-Match", "\"0\""));
    }

    private static RequestPostProcessor token(Society society, int member) {
        Role role = member == 0 ? Role.SECRETARY : Role.OWNER;
        UUID identity = society.members.get(member).identity;
        return jwt().jwt(jwt -> jwt.subject("rollout-" + identity).claim("userId", identity.toString())
                        .claim("tenantId", society.id.toString()).claim("authorizationVersion", 1L)
                        .claim("membershipAuthorizationVersion", 1L).claim("roles", List.of(role.name())))
                .authorities(new SimpleGrantedAuthority(role.authority()));
    }

    private JdbcTemplate owner() {
        return new JdbcTemplate(flyway.getConfiguration().getDataSource());
    }

    private void asOwner(UUID society, java.util.function.Consumer<JdbcTemplate> work) {
        var source = flyway.getConfiguration().getDataSource();
        JdbcTemplate owner = new JdbcTemplate(source);
        inSociety(owner, new TransactionTemplate(new DataSourceTransactionManager(source)), society, () -> {
            work.accept(owner);
            return null;
        });
    }

    private static <T> T inSociety(JdbcTemplate jdbc, TransactionTemplate transactions, UUID society, Supplier<T> work) {
        return transactions.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, society.toString());
            return work.get();
        });
    }

    private static UUID[] v56Resolutions() {
        return new UUID[] {closedMotion.id, closedTen.id, closedFour.id, openColours.id, openMotion.id, expired.id, guarded.id};
    }

    private static byte[] nonce() {
        byte[] nonce = new byte[BallotCrypto.NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        return nonce;
    }

    // --- the database as V56 leaves it --------------------------------------------------------------

    @TestConfiguration(proxyBeanMethods = false)
    static class V56WithResolutions {

        @Bean
        FlywayMigrationStrategy migrateToV56ThenUpgrade() {
            return flyway -> {
                Flyway.configure().configuration(flyway.getConfiguration()).target("56").load().migrate();
                var source = flyway.getConfiguration().getDataSource();
                new Seed(new JdbcTemplate(source), new TransactionTemplate(new DataSourceTransactionManager(source))).run();
                JdbcTemplate owner = new JdbcTemplate(source);
                String url = owner.execute((java.sql.Connection connection) -> connection.getMetaData().getURL());
                Flyway.configure().configuration(flyway.getConfiguration()).dataSource(url, DEPLOYER, "deployer")
                        .load().migrate();
                // Back to the owner that ran V50, whose policy on the help index names it, for the application's start.
                owner.execute("REASSIGN OWNED BY " + DEPLOYER + " TO CURRENT_USER");
                snapshot(owner, rowsAfterUpgrade);
            };
        }
    }

    /** Every row of the e-voting tables, in the columns V56 gave them; the first call, on V56, records those. */
    private static void snapshot(JdbcTemplate owner, Map<String, String> rows) {
        for (String table : List.of("governance_resolution", "governance_ballot_participation", "governance_ballot",
                "governance_resolution_tally", "governance_ballot_rejection")) {
            String columns = V56_COLUMNS.computeIfAbsent(table, name -> owner.queryForObject("""
                    SELECT string_agg(attname, ', ' ORDER BY attnum) FROM pg_attribute
                    WHERE attrelid = ?::regclass AND attnum > 0 AND NOT attisdropped
                    """, String.class, name));
            rows.put(table, owner.queryForObject("SELECT string_agg(r::text, E'\\n' ORDER BY r::text) FROM (SELECT " + columns
                    + " FROM " + table + ") r", String.class));
        }
    }

    /** Writes as V56's application did: its statements, as the runtime role, inside one society at a time. */
    private record Seed(JdbcTemplate jdbc, TransactionTemplate transactions) {

        void run() {
            first = society("First");
            second = society("Second");
            Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
            Instant tomorrow = now.plus(Duration.ofDays(1));
            closedMotion = resolution(first, "motion", MOTION, now, tomorrow);
            closedMotionDigest = voteAndClose(first, closedMotion, MOTION.size(), 0, 0, 1);
            closedTen = resolution(first, "ten", TEN, now, tomorrow);
            voteAndClose(first, closedTen, TEN.size(), 9, 3, 9);
            closedFour = resolution(second, "four", List.of("North", "South", "East", "West"), now, tomorrow);
            voteAndClose(second, closedFour, 4, 3, 1, 3);
            openColours = resolution(first, "colours", COLOURS, now, tomorrow);
            vote(first, openColours, 0, 4);
            openMotion = resolution(second, "open-motion", MOTION, now, tomorrow);
            vote(second, openMotion, 0, 0);
            expired = resolution(second, "expired", List.of("Yes", "No"), now.minus(Duration.ofHours(2)),
                    now.minus(Duration.ofHours(1)));
            guarded = resolution(first, "guarded", MOTION, now, tomorrow);
            as(first, () -> jdbc.update("""
                    INSERT INTO governance_ballot_rejection (id, tenant_id, resolution_id, identity_id, membership_id,
                        requested_unit_id, reason)
                    VALUES (?, ?, ?, ?, ?, NULL, 'ALREADY_VOTED')
                    """, UUID.randomUUID(), first.id, openColours.id, first.members.get(0).identity,
                    first.members.get(0).membership));
            storeCloseAnswer();
            snapshot(jdbc, rowsOnV56);
            handOverToDeployer();
        }

        private Society society(String name) {
            UUID id = UUID.randomUUID();
            UUID meeting = UUID.randomUUID();
            List<Member> members = new ArrayList<>();
            jdbc.update("INSERT INTO society(id, tenant_id, name, address, state) VALUES (?, ?, ?, 'Test address', 'MH')",
                    id, id, name);
            for (int index = 0; index < 3; index++) {
                Member member = new Member(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
                members.add(member);
                jdbc.update("INSERT INTO identity_account(id, firebase_uid, phone_number_cipher) VALUES (?, ?, '\\x01')",
                        member.identity, "rollout-" + member.identity);
                jdbc.update("""
                        INSERT INTO society_membership(id, tenant_id, identity_id, membership_type, status, roles,
                            authorization_version, claims_sync_version)
                        VALUES (?, ?, ?, 'RESIDENT', 'APPROVED', ?::jsonb, 1, 1)
                        """, member.membership, id, member.identity, index == 0 ? "[\"SECRETARY\"]" : "[\"OWNER\"]");
                jdbc.update("INSERT INTO society_unit(id, tenant_id, unit_label) VALUES (?, ?, ?)", member.unit, id,
                        "A-" + index);
            }
            UUID secretary = members.getFirst().identity;
            jdbc.update("""
                    INSERT INTO governance_meeting(id, tenant_id, meeting_type, title, agenda, venue, scheduled_at,
                        required_notice_days, scheduled_by, idempotency_key)
                    VALUES (?, ?, 'AGM', 'Annual general meeting', 'Repainting', 'Clubhouse', now() + interval '20 days', 14, ?, 'agm')
                    """, meeting, id, secretary);
            jdbc.update("""
                    INSERT INTO governance_voter_roll(tenant_id, meeting_id, record_date, voter_pool, vote_weighting,
                        total_weight, quorum_required, quorum_rule, frozen_at, frozen_by)
                    VALUES (?, ?, current_date, 'ALL_OWNERS', 'PER_FLAT', 3, 2, 'MAHARASHTRA_DEFAULT', now(), ?)
                    """, id, meeting, secretary);
            for (Member member : members) {
                jdbc.update("INSERT INTO governance_voter_roll_entry(id, tenant_id, meeting_id, membership_id, unit_id, weight)"
                        + " VALUES (?, ?, ?, ?, ?, 1)", member.line, id, meeting, member.membership, member.unit);
            }
            return new Society(id, meeting, members);
        }

        private Resolution resolution(Society society, String key, List<String> options, Instant opensAt, Instant closesAt) {
            Resolution resolution = new Resolution(UUID.randomUUID(), key);
            as(society, () -> {
                jdbc.update("""
                        INSERT INTO governance_resolution (id, tenant_id, meeting_id, title, body, options, opens_at, closes_at,
                            created_by, created_at, idempotency_key)
                        VALUES (?, ?, ?, ?, 'Put on V56', ?::jsonb, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                        """, resolution.id, society.id, society.meeting, key, new JsonMapper().writeValueAsString(options),
                        Timestamp.from(opensAt), Timestamp.from(closesAt), society.members.getFirst().identity,
                        Timestamp.from(opensAt), key);
                return audit(society, "RESOLUTION_OPENED", resolution.id, resolution);
            });
            return resolution;
        }

        private BallotCrypto.Ballot vote(Society society, Resolution resolution, int member, int option) {
            byte[] nonce = nonce();
            byte[] commitment = BallotCrypto.commitment(resolution.id, option, nonce);
            Member voter = society.members.get(member);
            UUID participation = UUID.randomUUID();
            as(society, () -> {
                jdbc.update("""
                        INSERT INTO governance_ballot_participation (id, tenant_id, resolution_id, roll_entry_id, membership_id,
                            unit_id, weight, cast_at)
                        VALUES (?, ?, ?, ?, ?, ?, 1, clock_timestamp())
                        """, participation, society.id, resolution.id, voter.line, voter.membership, voter.unit);
                jdbc.update("""
                        INSERT INTO governance_ballot (tenant_id, resolution_id, commitment, option_index, weight, nonce)
                        VALUES (?, ?, ?, ?, 1, ?)
                        """, society.id, resolution.id, commitment, option, nonce);
                return audit(society, "VOTE_RECORDED", participation, resolution);
            });
            return new BallotCrypto.Ballot(commitment, option, 1, nonce);
        }

        /** Every member votes, in order, and the Secretary closes; returns the tally digest. */
        private byte[] voteAndClose(Society society, Resolution resolution, int optionCount, int... choices) {
            List<BallotCrypto.Ballot> ballots = new ArrayList<>();
            int[] totals = new int[optionCount];
            for (int member = 0; member < choices.length; member++) {
                ballots.add(vote(society, resolution, member, choices[member]));
                totals[choices[member]]++;
            }
            byte[] root = BallotCrypto.merkleRoot(BallotCrypto.leaves(BallotCrypto.sorted(ballots)));
            byte[] digest = BallotCrypto.tallyDigest(resolution.id, root, 3, 3, 3, 3, 3, totals, totals);
            UUID operation = BallotCrypto.auditOperationId(digest);
            UUID secretary = society.members.getFirst().identity;
            String json = new JsonMapper().writeValueAsString(totals);
            as(society, () -> {
                jdbc.update("""
                        UPDATE governance_resolution SET status = 'CLOSED', closed_at = now(), closed_by = ?
                        WHERE tenant_id = ? AND id = ? AND status = 'OPEN'
                        """, secretary, society.id, resolution.id);
                jdbc.update("""
                        INSERT INTO governance_resolution_tally (tenant_id, resolution_id, roll_weight, ballot_count, ballot_weight,
                            participation_count, participation_weight, option_weights, option_ballots, merkle_root, tally_digest,
                            audit_operation_id, tallied_at, tallied_by)
                        VALUES (?, ?, 3, 3, 3, 3, 3, ?::jsonb, ?::jsonb, ?, ?, ?, now(), ?)
                        """, society.id, resolution.id, json, json, root, digest, operation, secretary);
                return audit(society, "RESOLUTION_TALLIED", operation, resolution);
            });
            return digest;
        }

        /** V56's stored answer to the Secretary's close of the first motion: no result and no outcomeMatches. */
        private void storeCloseAnswer() {
            String scope = "POST /api/v1/resolutions/{id}/close";
            JsonMapper json = new JsonMapper();
            byte[] request = json.writeValueAsBytes(List.of(first.members.getFirst().identity, closedMotion.id, 0L));
            byte[] hash;
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                digest.update(scope.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                hash = digest.digest(request);
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
            String body = """
                    {"resolutionId":"%s","title":"motion","status":"CLOSED","closedAt":"%s","rollWeight":3,"ballotCount":3,
                     "ballotWeight":3,"participationCount":3,"participationWeight":3,
                     "options":[{"option":0,"label":"For","weight":2,"ballots":2},{"option":1,"label":"Against","weight":1,"ballots":1},
                                {"option":2,"label":"Abstain","weight":0,"ballots":0}],
                     "merkleRoot":"00","tallyDigest":"%s","auditOperationId":"%s","auditChainPosition":5,"talliedAt":"%s",
                     "verification":{"ballotsMatchCommitments":true,"totalsMatch":true,"merkleRootMatches":true,
                                     "digestMatches":true,"inAuditChain":true,"verified":true}}
                    """.formatted(closedMotion.id, Instant.now(), HEX.formatHex(closedMotionDigest),
                    BallotCrypto.auditOperationId(closedMotionDigest), Instant.now());
            as(first, () -> jdbc.update("""
                    INSERT INTO idempotency_record (tenant_id, scope, idempotency_key, request_hash, response_status, response_body)
                    VALUES (?, ?, ?, ?, 200, ?::jsonb)
                    """, first.id, scope, CLOSE_KEY, hash, body));
        }

        private int audit(Society society, String action, UUID operation, Resolution resolution) {
            return jdbc.update("""
                    INSERT INTO audit_log (tenant_id, action, operation_id, resource_type, resource_id)
                    VALUES (?, ?, ?, 'governance_resolution', ?)
                    """, society.id, action, operation, resolution.id);
        }

        private void as(Society society, Supplier<Integer> work) {
            inSociety(jdbc, transactions, society.id, () -> {
                jdbc.execute("SET LOCAL ROLE " + TestcontainersConfiguration.APP_RUNTIME_ROLE);
                return work.get();
            });
        }

        /** The schema's owner in production need not be a superuser, so the upgrade runs as one that is not. */
        private void handOverToDeployer() {
            jdbc.execute("CREATE ROLE " + DEPLOYER + " LOGIN PASSWORD 'deployer' NOSUPERUSER NOBYPASSRLS");
            jdbc.execute("GRANT societix_outbox_queue_reader TO " + DEPLOYER);
            jdbc.execute("""
                    DO $$ DECLARE r record; BEGIN
                      EXECUTE format('ALTER DATABASE %%I OWNER TO %1$s', current_database());
                      FOR r IN SELECT c.oid::regclass AS n FROM pg_class c
                               WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p') LOOP
                        EXECUTE format('ALTER TABLE %%s OWNER TO %1$s', r.n);
                      END LOOP;
                      FOR r IN SELECT p.oid::regprocedure AS n FROM pg_proc p
                               WHERE p.pronamespace = 'public'::regnamespace AND p.proowner = current_user::regrole
                                 AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.objid = p.oid AND d.deptype = 'e') LOOP
                        EXECUTE format('ALTER FUNCTION %%s OWNER TO %1$s', r.n);
                      END LOOP;
                    END $$
                    """.formatted(DEPLOYER));
        }
    }
}
