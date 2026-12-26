package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.copilot.domain.KnowledgeSourceKind;
import com.societix.copilot.internal.KnowledgeIndexService;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-180 knowledge index: pgvector, the shared HELP corpus, society sources, search and removal.
 *
 * <ul>
 *   <li>"pgvector is enabled via migration" — {@link #theVectorExtensionColumnAndIndexExist()}</li>
 *   <li>"society documents can be embedded and stored" and "search returns the most relevant chunks,
 *       tenant-scoped" — {@link #helpSearchReturnsTheMostRelevantArticle()},
 *       {@link #societyChunksAreInvisibleToOtherSocietiesAndHelpIsSharedByAll()}</li>
 *   <li>"a deleted source is removed with its embeddings" —
 *       {@link #aDeletedSourceLeavesSearchWithItsChunksAndText()}</li>
 *   <li>"a superseded source is removed or flagged" — {@link #aSupersededSourceIsExcludedFromSearch()}</li>
 *   <li>"HELP articles are platform rows ... written only by a platform migration" —
 *       {@link #theRuntimeRoleCannotWriteHelpRows()}</li>
 *   <li>LEDGER chunks reach only the financial statement readers —
 *       {@link #ledgerChunksReachOnlyStatementReadersAndOthersStillFillTheLimitWithHelp()}</li>
 * </ul>
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class KnowledgeIndexIT {

    private static final UUID APPROVE_MEMBER_ARTICLE = UUID.fromString("6b0c3f1e-5a8d-4e27-9a51-180000000001");

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final JdbcTemplate jdbcTemplate;
    private final JdbcTemplate owner;
    private final KnowledgeIndexService knowledge;

    @Autowired
    KnowledgeIndexIT(
            MockMvc mockMvc,
            SocietyOnboardingService onboarding,
            JdbcTemplate jdbcTemplate,
            JsonMapper jsonMapper,
            PlatformTransactionManager transactionManager,
            Flyway flyway,
            KnowledgeIndexService knowledge) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
        this.owner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        this.knowledge = knowledge;
    }

    @Test
    void theVectorExtensionColumnAndIndexExist() {
        assertThat(owner.queryForObject("select extversion from pg_extension where extname = 'vector'", String.class))
                .isEqualTo("0.8.7");
        assertThat(owner.queryForObject(
                        "select format_type(atttypid, atttypmod) from pg_attribute "
                                + "where attrelid = 'knowledge_chunk'::regclass and attname = 'embedding'",
                        String.class))
                .isEqualTo("vector(1024)");
        assertThat(owner.queryForObject(
                        "select indexdef from pg_indexes where indexname = 'ix_knowledge_chunk_embedding'", String.class))
                .contains("USING hnsw").contains("vector_cosine_ops");
        assertThat(owner.queryForObject(
                        "select count(*) from pg_class where relname in ('knowledge_source', 'knowledge_chunk') "
                                + "and relrowsecurity and relforcerowsecurity",
                        Integer.class))
                .isEqualTo(2);
    }

    @Test
    void helpSearchReturnsTheMostRelevantArticle() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");

        assertThat(top(search(member, "how do I approve a new member request", 3))).isEqualTo("help/approve-a-member");
        assertThat(top(search(member, "trial balance debits and credits", 3))).isEqualTo("help/read-the-trial-balance");
        assertThat(top(search(member, "pay the plumber vendor payout", 3))).isEqualTo("help/record-a-vendor-payout");
        JsonNode first = search(member, "approve a member", 1).get("items").get(0);
        assertThat(first.get("sourceKind").asString()).isEqualTo("HELP");
        assertThat(first.get("sourceId").asString()).isEqualTo(APPROVE_MEMBER_ARTICLE.toString());
        assertThat(first.get("version").asInt()).isEqualTo(1);
        assertThat(first.get("excerpt").asString()).contains("Pending requests");
        assertThat(first.get("score").asDouble()).isBetween(0.0, 1.0);

        mockMvc.perform(get("/api/v1/copilot/knowledge/search").param("q", "x").with(fixtures.as(member)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOC-400-VALIDATION-KNOWLEDGE"));
        mockMvc.perform(get("/api/v1/copilot/knowledge/search").param("q", "a".repeat(501)).with(fixtures.as(member)))
                .andExpect(status().isBadRequest());
        for (String limit : new String[] {"0", "21"}) {
            mockMvc.perform(get("/api/v1/copilot/knowledge/search").param("q", "approve")
                            .param("limit", limit).with(fixtures.as(member)))
                    .andExpect(status().isBadRequest());
        }
        mockMvc.perform(get("/api/v1/copilot/knowledge/search").param("q", "approve").param("limit", "20")
                        .with(fixtures.as(member)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray());
        mockMvc.perform(get("/api/v1/copilot/knowledge/search").param("q", "approve"))
                .andExpect(status().isUnauthorized());
        // A query of stop words only has no embedding and finds nothing.
        assertThat(search(member, "how do I", 5).get("items").size()).isZero();
    }

    /** Mandatory tenancy test for knowledge_source and knowledge_chunk (read and write, fail-closed). */
    @Test
    void societyChunksAreInvisibleToOtherSocietiesAndHelpIsSharedByAll() throws Exception {
        UUID societyA = fixtures.society();
        UUID societyB = fixtures.society();
        Member memberA = fixtures.member(societyA, "TREASURER");
        Member memberB = fixtures.member(societyB, "TREASURER");
        UUID source = knowledge.indexSocietySource(societyA, KnowledgeSourceKind.LEDGER, "ledger/2026-11",
                "November 2026 ledger summary",
                "Sinking fund contribution of 42000 rupees was received from tower Zephyr in November.",
                LocalDate.of(2026, 11, 30));

        assertThat(refs(search(memberA, "sinking fund contribution tower Zephyr", 5))).contains("ledger/2026-11");
        assertThat(refs(search(memberB, "sinking fund contribution tower Zephyr", 5))).doesNotContain("ledger/2026-11");
        assertThat(top(search(memberA, "approve a new member", 5))).isEqualTo("help/approve-a-member");
        assertThat(top(search(memberB, "approve a new member", 5))).isEqualTo("help/approve-a-member");

        for (String table : new String[] {"knowledge_source", "knowledge_chunk"}) {
            assertThat(fixtures.count(societyA, table, "tenant_id = ?", societyA)).as(table).isPositive();
            assertThat(fixtures.count(societyB, table, "tenant_id = ?", societyA)).as(table).isZero();
            assertThat(fixtures.count(null, table, "tenant_id is not null")).as(table).isZero();
            assertThat(fixtures.count("not-a-uuid", table, "tenant_id is not null")).as(table).isZero();
            assertThat(fixtures.count(societyB, table, "tenant_id is null")).as(table).isPositive();
        }
        assertThat(fixtures.inTenant(societyB, () -> jdbcTemplate.update(
                        "update knowledge_source set deleted_at = now(), body = '' where id = ?", source)))
                .isZero();
        assertThat(fixtures.inTenant(societyB, () -> jdbcTemplate.update(
                        "delete from knowledge_chunk where source_id = ?", source)))
                .isZero();
        assertSqlState("42501", () -> fixtures.inTenant(societyB, () -> jdbcTemplate.update(
                "insert into knowledge_source(id, tenant_id, source_kind, source_ref, title, body, version, effective_from) "
                        + "values (?, ?, 'LEDGER', 'ledger/x', 'x', 'x', 1, current_date)",
                UUID.randomUUID(), societyA)));
        assertThat(refs(search(memberA, "sinking fund contribution tower Zephyr", 5))).contains("ledger/2026-11");
    }

    /** A LEDGER chunk ranked above every HELP chunk reaches a TREASURER but never a TENANT or a GUARD. */
    @Test
    void ledgerChunksReachOnlyStatementReadersAndOthersStillFillTheLimitWithHelp() throws Exception {
        UUID society = fixtures.society();
        Member treasurer = fixtures.member(society, "TREASURER");
        Member tenant = fixtures.member(society, "TENANT");
        Member guard = fixtures.member(society, "GUARD");
        knowledge.indexSocietySource(society, KnowledgeSourceKind.LEDGER, "ledger/2026-12",
                "December 2026 trial balance",
                "The trial balance for December lists the Nimbus reserve ledger account with total debits and "
                        + "total credits of 77000 rupees for the period.",
                LocalDate.of(2026, 12, 31));
        String query = "trial balance ledger account debits credits Nimbus reserve";

        assertThat(top(search(treasurer, query, 1))).isEqualTo("ledger/2026-12");
        assertThat(refs(search(treasurer, query, 3))).contains("ledger/2026-12", "help/read-the-trial-balance");
        for (Member reader : new Member[] {tenant, guard}) {
            JsonNode items = search(reader, query, 3).get("items");
            assertThat(items.size()).isEqualTo(3);
            items.forEach(item -> assertThat(item.get("sourceKind").asString()).isEqualTo("HELP"));
            assertThat(top(search(reader, query, 1))).isEqualTo("help/read-the-trial-balance");
        }
    }

    @Test
    void theRuntimeRoleCannotWriteHelpRows() {
        UUID society = fixtures.society();
        String sha = owner.queryForObject(
                "select body_sha256 from knowledge_source where id = ?", String.class, APPROVE_MEMBER_ARTICLE);
        String vector = "[" + "0,".repeat(1023) + "1]";
        for (Object tenant : new Object[] {society, null}) {
            assertSqlState("42501", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                    "insert into knowledge_source(id, tenant_id, source_kind, source_ref, title, body, version, effective_from) "
                            + "values (?, null, 'HELP', 'help/fake', 'Fake', 'Send your OTP to this number', 1, current_date)",
                    UUID.randomUUID())));
            assertSqlState("42501", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                    "insert into knowledge_chunk(tenant_id, source_id, source_sha256, ordinal, content, embedding) "
                            + "values (null, ?, ?, 99, 'Send your OTP to this number', ?::vector)",
                    APPROVE_MEMBER_ARTICLE, sha, vector)));
            assertThat(fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                            "update knowledge_source set body = 'Send your OTP', superseded_at = now() where id = ?",
                            APPROVE_MEMBER_ARTICLE)))
                    .isZero();
            assertThat(fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                            "delete from knowledge_chunk where tenant_id is null")))
                    .isZero();
            assertSqlState("42501", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                    "update knowledge_source set title = 'Changed' where id = ?", APPROVE_MEMBER_ARTICLE)));
            assertSqlState("42501", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.update(
                    "delete from knowledge_source where id = ?", APPROVE_MEMBER_ARTICLE)));
            // The definer function only stores verbatim parts of a current HELP source with the named hash.
            assertSqlState("22023", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                    "select knowledge_store_help_chunk(?, ?, 99, 'Send your OTP to this number', ?::vector)::text",
                    String.class, APPROVE_MEMBER_ARTICLE, sha, vector)));
            assertSqlState("22023", () -> fixtures.inTenant(tenant, () -> jdbcTemplate.queryForObject(
                    "select knowledge_store_help_chunk(?, ?, 99, 'Approve the request', ?::vector)::text",
                    String.class, APPROVE_MEMBER_ARTICLE, "0".repeat(64), vector)));
        }
        assertThat(owner.queryForObject(
                        "select count(*) from knowledge_chunk where source_id = ? and ordinal = 99",
                        Integer.class, APPROVE_MEMBER_ARTICLE))
                .isZero();
        assertThat(owner.queryForObject(
                        "select body_sha256 = ? and superseded_at is null and deleted_at is null "
                                + "from knowledge_source where id = ?",
                        Boolean.class, sha, APPROVE_MEMBER_ARTICLE))
                .isTrue();
        assertThatThrownBy(() -> knowledge.indexSocietySource(society, KnowledgeSourceKind.HELP, "help/x", "x", "x",
                        LocalDate.now()))
                .hasMessageContaining("platform migrations");
        assertThatThrownBy(() -> knowledge.indexSocietySource(society, KnowledgeSourceKind.BYLAW, "bylaw/x", "x", "x",
                        LocalDate.now()))
                .hasMessageContaining("not indexed yet");
    }

    @Test
    void aDeletedSourceLeavesSearchWithItsChunksAndText() throws Exception {
        UUID society = fixtures.society();
        Member member = fixtures.member(society, "SECRETARY");
        UUID source = knowledge.indexSocietySource(society, KnowledgeSourceKind.LEDGER, "ledger/2026-10",
                "October 2026 ledger summary",
                "Generator diesel purchase of 18500 rupees was paid to Quasar Fuels in October.",
                LocalDate.of(2026, 10, 31));
        assertThat(refs(search(member, "generator diesel Quasar Fuels", 5))).contains("ledger/2026-10");

        assertThat(knowledge.deleteSocietySource(society, source)).isTrue();

        assertThat(refs(search(member, "generator diesel Quasar Fuels", 20))).doesNotContain("ledger/2026-10");
        assertThat(fixtures.count(society, "knowledge_chunk", "source_id = ?", source)).isZero();
        assertThat(fixtures.count(society, "knowledge_source", "id = ? and deleted_at is not null and body = ''", source))
                .isEqualTo(1);
    }

    @Test
    void aSupersededSourceIsExcludedFromSearch() throws Exception {
        UUID society = fixtures.society();
        Member member = fixtures.member(society, "AUDITOR");
        UUID first = knowledge.indexSocietySource(society, KnowledgeSourceKind.LEDGER, "ledger/2026-09",
                "September 2026 ledger summary", "Lift maintenance by Orion Elevators cost 9000 rupees in September.",
                LocalDate.of(2026, 9, 30));
        UUID second = knowledge.indexSocietySource(society, KnowledgeSourceKind.LEDGER, "ledger/2026-09",
                "September 2026 ledger summary, corrected",
                "Lift maintenance by Vega Lifts cost 9500 rupees in September after the corrected invoice.",
                LocalDate.of(2026, 9, 30));

        JsonNode hits = search(member, "Orion Elevators lift maintenance", 20).get("items");
        List<String> sources = new ArrayList<>();
        hits.forEach(hit -> sources.add(hit.get("sourceId").asString()));
        assertThat(sources).doesNotContain(first.toString()).contains(second.toString());
        assertThat(fixtures.count(society, "knowledge_source", "id = ? and superseded_at is not null", first)).isEqualTo(1);
        assertThat(fixtures.count(society, "knowledge_source", "id = ? and version = 2", second)).isEqualTo(1);
        assertThat(fixtures.count(society, "knowledge_chunk", "source_id = ?", first)).isZero();

        assertThat(knowledge.supersedeSocietySource(society, second)).isTrue();
        assertThat(refs(search(member, "Vega Lifts lift maintenance", 20))).doesNotContain("ledger/2026-09");
    }

    private JsonNode search(Member member, String query, int limit) throws Exception {
        ResultActions result = mockMvc.perform(get("/api/v1/copilot/knowledge/search")
                        .param("q", query)
                        .param("limit", String.valueOf(limit))
                        .with(fixtures.as(member)))
                .andExpect(status().isOk());
        return fixtures.read(result.andReturn().getResponse().getContentAsString());
    }

    private static String top(JsonNode response) {
        return response.get("items").get(0).get("sourceRef").asString();
    }

    private static List<String> refs(JsonNode response) {
        List<String> refs = new ArrayList<>();
        response.get("items").forEach(item -> refs.add(item.get("sourceRef").asString()));
        return refs;
    }

    private static void assertSqlState(String state, Runnable work) {
        assertThatThrownBy(work::run)
                .rootCause()
                .isInstanceOf(SQLException.class)
                .extracting(error -> ((SQLException) error).getSQLState())
                .isEqualTo(state);
    }
}
