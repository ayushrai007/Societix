package com.societix;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-143: the personal-data map. {@code docs/privacy/data-map.json} says, for every table, why it
 * exists, the lawful basis, how long it is kept and which columns are personal data.
 * {@code docs/privacy/data-map.md} is generated from it and from the migrated schema; run this test
 * with {@code SOCIETIX_DATA_MAP_WRITE=true} to write it again after a migration.
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@Import(TestcontainersConfiguration.class)
class DataMapIT {

    private static final Path CLASSIFICATION = Path.of("../docs/privacy/data-map.json");
    private static final Path DOCUMENT = Path.of("../docs/privacy/data-map.md");
    private static final String NONE = "NONE";
    private static final String KEPT = "KEPT";
    /** A column that points at a person: a membership, an identity, or whoever did something. */
    private static final Pattern LINK = Pattern.compile(
            "(membership_id|identity_id|resident_id|maker_id|checker_id|decider_id|decision_actor_id|_by|_by_guard)$"
                    + "|^actor(_id)?$");
    /** A column of free text that a person wrote and that may mention a person. */
    private static final Set<String> FREE_TEXT = Set.of("note", "remarks", "reason", "description", "body",
            "body_markdown", "memo", "narration", "message", "detail", "details", "outcome", "agenda", "content",
            "title", "question", "scope", "close_reason", "cancel_reason", "decision_reason", "rejection_reason",
            "adjustment_reason");
    /**
     * A column whose name suggests it identifies a person directly. Such a column must be classified
     * by hand in data-map.json, as personal or as NONE, so a new one cannot slip in unnoticed.
     */
    private static final Pattern NEEDS_A_DECISION = Pattern.compile(
            "name|phone|email|(^|_)pan(_|$)|address|cipher|_enc$|firebase|registration|last4|ifsc|gstin|photo|beneficiary");
    /** What the erasure of SOC-143 overwrites. The map and the code must agree. */
    private static final Set<String> ERASED_BY_THE_CODE = Set.of("identity_account.firebase_uid",
            "identity_account.phone_number_cipher", "society_membership.display_name",
            "society_membership.email_cipher", "society_membership.name_verified_at",
            "society_membership.name_verified_by_firebase_uid");

    private final JdbcTemplate schemaOwner;
    private final JsonMapper jsonMapper;

    @Autowired
    DataMapIT(Flyway flyway, JsonMapper jsonMapper) {
        this.schemaOwner = new JdbcTemplate(flyway.getConfiguration().getDataSource());
        this.jsonMapper = jsonMapper;
    }

    /** How one column is classified: {@code kind} is DIRECT, LINK, FREE_TEXT or NONE. */
    private record Classified(String kind, String onErasure) {
        boolean personal() {
            return !NONE.equals(kind);
        }
    }

    // Acceptance: docs/privacy/data-map.md covers every migration's tables and columns.
    @Test
    void everyTableOfTheMigratedSchemaIsInTheMapAndNothingElseIs() throws Exception {
        Map<String, List<String>> schema = schema();
        JsonNode tables = classification();
        assertThat(new TreeSet<>(tables.propertyNames())).as("tables in docs/privacy/data-map.json")
                .containsExactlyElementsOf(schema.keySet());
        List<String> unknownColumns = new ArrayList<>();
        tables.properties().forEach(table -> table.getValue().get("columns").propertyNames().stream()
                .filter(column -> !schema.get(table.getKey()).contains(column))
                .forEach(column -> unknownColumns.add(table.getKey() + "." + column)));
        assertThat(unknownColumns).as("columns in data-map.json that the schema does not have").isEmpty();
    }

    @Test
    void aColumnThatLooksLikeItIdentifiesAPersonIsClassifiedByHand() throws Exception {
        JsonNode tables = classification();
        List<String> undecided = new ArrayList<>();
        schema().forEach((table, columns) -> columns.stream()
                .filter(column -> NEEDS_A_DECISION.matcher(column).find() && !LINK.matcher(column).find()
                        && !tables.get(table).get("columns").has(column))
                .forEach(column -> undecided.add(table + "." + column)));
        assertThat(undecided).as("columns to classify in docs/privacy/data-map.json, as personal data or as NONE")
                .isEmpty();
    }

    @Test
    void theMapSaysErasedForExactlyTheColumnsTheErasureOverwrites() throws Exception {
        JsonNode tables = classification();
        Set<String> erased = new TreeSet<>();
        schema().forEach((table, columns) -> columns.stream()
                .filter(column -> "ERASED".equals(classify(tables, table, column).onErasure()))
                .forEach(column -> erased.add(table + "." + column)));
        assertThat(erased).containsExactlyInAnyOrderElementsOf(ERASED_BY_THE_CODE);
    }

    @Test
    void theDataMapDocumentMatchesTheSchemaAndTheClassification() throws Exception {
        String generated = document(schema(), classification());
        if ("true".equals(System.getenv("SOCIETIX_DATA_MAP_WRITE"))) {
            Files.writeString(DOCUMENT, generated, StandardCharsets.UTF_8);
        }
        assertThat(Files.readString(DOCUMENT, StandardCharsets.UTF_8))
                .as("docs/privacy/data-map.md is out of date; run DataMapIT with SOCIETIX_DATA_MAP_WRITE=true")
                .isEqualTo(generated);
    }

    /** Every table of the public schema with its columns, in column order. */
    private Map<String, List<String>> schema() {
        Map<String, List<String>> schema = new TreeMap<>();
        schemaOwner.query("""
                SELECT c.table_name, c.column_name FROM information_schema.columns c
                JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name
                WHERE c.table_schema = 'public' AND t.table_type = 'BASE TABLE'
                    AND c.table_name <> 'flyway_schema_history'
                ORDER BY c.table_name, c.ordinal_position
                """, row -> {
            schema.computeIfAbsent(row.getString(1), table -> new ArrayList<>()).add(row.getString(2));
        });
        return schema;
    }

    private JsonNode classification() throws Exception {
        return jsonMapper.readTree(Files.readString(CLASSIFICATION, StandardCharsets.UTF_8)).get("tables");
    }

    /** The hand-written entry if there is one; otherwise by the column's name. */
    private static Classified classify(JsonNode tables, String table, String column) {
        JsonNode explicit = tables.get(table).get("columns").get(column);
        if (explicit != null) {
            String[] parts = explicit.asString().split(":");
            return new Classified(parts[0], parts.length > 1 ? parts[1] : KEPT);
        }
        if (LINK.matcher(column).find()) {
            return new Classified("LINK", KEPT);
        }
        return new Classified(FREE_TEXT.contains(column) ? "FREE_TEXT" : NONE, KEPT);
    }

    private static String document(Map<String, List<String>> schema, JsonNode tables) {
        StringBuilder page = new StringBuilder("""
                # Personal-data map

                Every table and column of the database, with why it is kept and what happens to it when a
                former member's data is erased (SOC-143). Generated by `DataMapIT` from the migrated schema and
                [data-map.json](data-map.json). Do not edit this file: change `data-map.json` and run that test
                with `SOCIETIX_DATA_MAP_WRITE=true`. The retention periods and lawful bases are Societix's
                working positions and have not been confirmed by counsel.

                ## How to read it

                | Personal data | Meaning |
                |---|---|
                | Direct | Identifies a person by itself: a name, phone number, email, sign-in id, PAN, bank account, vehicle number |
                | Link | The id of a membership or login, or of whoever did something. It identifies a person only through `society_membership` and `identity_account` |
                | Free text | Text a person typed, which may mention a person |

                | On erasure | Meaning |
                |---|---|
                | Erased | Overwritten when a former member's erasure is carried out |
                | Purged | Deleted on a schedule by a retention job, whether or not anyone asks |
                | Kept | Stays, for the reason in the table's retention line. A link then leads to a membership with no name |

                Columns are classified by name unless `data-map.json` says otherwise: a column ending in
                `membership_id`, `identity_id`, `resident_id` or `_by` is a link, and a column named `note`,
                `description`, `body` and the like is free text. A column whose name suggests a direct
                identifier (name, phone, email, PAN, address and so on) must be classified by hand, or the build fails.

                ## Gaps

                These personal data are not erased by an erasure request today:

                - **Vehicle numbers** (`vehicle`): the application cannot overwrite a registered number.
                - **In-app notifications** (`resident_notification`): the inbox text is kept.
                - **Workers** (`worker`): a worker is not a member and has no way to ask for erasure yet.
                - **Imported ledger names** (`import_ledger_mapping.source_name`): an imported name cannot be tied to a
                  member reliably. The uploaded import file itself is not stored.
                - **Free text** anywhere: a ticket or a note that mentions a person by name is kept as written.
                - **The Firebase account** outside Societix is not deleted; only Societix's copy of the sign-in id is.

                ## Tables
                """);
        schema.forEach((table, columns) -> {
            JsonNode entry = tables.get(table);
            page.append("\n### ").append(table).append("\n\n").append(entry.get("purpose").asString())
                    .append(".\n\n- **Lawful basis:** ").append(entry.get("basis").asString())
                    .append("\n- **Retention:** ").append(entry.get("retention").asString()).append('\n');
            List<String> plain = new ArrayList<>();
            StringBuilder personal = new StringBuilder();
            for (String column : columns) {
                Classified classified = classify(tables, table, column);
                if (classified.personal()) {
                    personal.append("| `").append(column).append("` | ").append(label(classified.kind())).append(" | ")
                            .append(label(classified.onErasure())).append(" |\n");
                } else {
                    plain.add("`" + column + "`");
                }
            }
            if (!personal.isEmpty()) {
                page.append("\n| Column | Personal data | On erasure |\n|---|---|---|\n").append(personal);
            }
            page.append("\nNot personal: ").append(plain.isEmpty() ? "none" : String.join(", ", plain)).append(".\n");
        });
        return page.toString();
    }

    /** {@code FREE_TEXT} as "Free text". */
    private static String label(String value) {
        String words = value.replace('_', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }
}
