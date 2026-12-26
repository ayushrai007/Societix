package com.societix;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * SOC-8: generates the entity-relationship diagrams in {@code docs/diagrams/erd/} from the Flyway
 * migrations, one Mermaid file per module, and fails when the committed files differ.
 *
 * <p>It runs every migration on an empty PostgreSQL, reads tables, columns and keys from the catalog,
 * and renders them in a fixed order. To regenerate after a schema change, run it with
 * {@code SOCIETIX_ERD_WRITE=true}:
 *
 * <pre>SOCIETIX_ERD_WRITE=true ./mvnw verify -Dtest=none -Dit.test=ErdDiagramIT -Dsurefire.failIfNoSpecifiedTests=false</pre>
 *
 * <p>A new table must be added to {@link #MODULES}; the test fails until it is.
 */
@Testcontainers
class ErdDiagramIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new TestcontainersConfiguration().postgresContainer();

    /** Owning module of each table, by the code that writes it. */
    private static final Map<String, List<String>> MODULES = modules();

    private static Map<String, List<String>> modules() {
        Map<String, List<String>> modules = new LinkedHashMap<>();
        modules.put("platform-identity", List.of(
                "identity_account", "platform_admin_account", "society_membership",
                "society_unit", "unit_application", "unit_occupancy", "unit_ownership", "society_block",
                "unit_label_history", "unit_meter", "member_consent_event"));
        modules.put("platform-society", List.of("society", "society_holiday", "society_setting"));
        modules.put("platform-outbox-and-jobs", List.of("outbox", "outbox_handler_receipt", "shedlock", "job_run"));
        modules.put("platform-notification", List.of(
                "resident_notification", "notification_delivery_attempt", "whatsapp_delivery_attempt",
                "resident_notification_preference"));
        modules.put("platform-audit", List.of("audit_log", "access_log", "access_log_checkpoint"));
        modules.put("platform-files", List.of("stored_file"));
        modules.put("platform-idempotency", List.of("idempotency_record"));
        modules.put("platform-approval", List.of(
                "approval_policy", "approval_level", "approval_round", "approval_decision"));
        modules.put("governance", List.of(
                "governance_meeting", "governance_meeting_notice", "governance_notice", "governance_notice_delivery",
                "governance_notice_policy",
                "governance_notice_recipient", "governance_voting_policy", "governance_meeting_voting",
                "governance_voter_roll", "governance_voter_roll_entry", "governance_meeting_attendance",
                "committee_term", "committee_term_seat", "committee_delegation", "committee_handover", "committee_handover_pack",
                "committee_handover_acknowledgement", "committee_handover_signatory_plan", "committee_access_change",
                "poll", "poll_response",
                "society_document_folder", "society_document", "society_document_version",
                "governance_resolution", "governance_ballot_participation", "governance_ballot",
                "governance_resolution_tally", "governance_ballot_rejection"));
        modules.put("helpdesk", List.of("ticket", "ticket_event"));
        modules.put("assets", List.of("asset_category", "asset", "asset_event"));
        modules.put("copilot", List.of("copilot_query_log", "knowledge_source", "knowledge_chunk"));
        modules.put("migration", List.of("import_job", "import_ledger_mapping", "import_row_error"));
        modules.put("amenities", List.of("amenity", "amenity_unit", "amenity_slot_template", "amenity_policy",
                "amenity_closure"));
        modules.put("treasury", List.of(
                "accounting_financial_year", "accounting_period", "accounting_period_event",
                "accounting_period_policy", "accounting_period_request", "ledger_account", "ledger_transaction", "ledger_entry",
                "vendor", "vendor_bank_revision", "vendor_legacy_reference", "vendor_payout", "payout_action", "vendor_contract",
                "vendor_contract_renewal_reminder", "bank_account", "ledger_voucher", "ledger_voucher_line",
                "ledger_voucher_series", "payout_provider_event", "payout_reconciliation_case", "payout_provider_submission",
                "vendor_bill", "payout_allocation",
                "bank_signatory"));
        modules.put("gate", List.of("gate_entry_point", "gate_device", "gate_guard_shift", "gate_policy",
                "gate_visit", "gate_operation", "gate_visit_recipient", "gate_delivery_preference", "gate_parcel",
                "gate_visit_hold", "vehicle", "vehicle_tag", "parking_area", "parking_slot", "parking_allotment",
                "worker", "worker_assignment", "worker_credential", "worker_entry", "worker_entry_request"));
        return modules;
    }

    private static final Path OUTPUT = Path.of(System.getProperty("user.dir"))
            .resolve("../docs/diagrams/erd").normalize();

    @Test
    void committedErdMatchesTheMigrations() throws Exception {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .placeholders(Map.of("app_runtime_role", TestcontainersConfiguration.APP_RUNTIME_ROLE))
                .load()
                .migrate();
        Schema schema;
        try (Connection connection = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            schema = Schema.read(statement);
        }

        TreeSet<String> unmapped = new TreeSet<>(schema.columns().keySet());
        MODULES.values().forEach(unmapped::removeAll);
        assertThat(unmapped).as("tables with no module in ErdDiagramIT.MODULES").isEmpty();

        Map<String, String> expected = new TreeMap<>();
        MODULES.forEach((module, tables) -> expected.put(module + ".md", render(module, tables, schema)));

        if (Boolean.parseBoolean(System.getenv("SOCIETIX_ERD_WRITE"))) {
            Files.createDirectories(OUTPUT);
            try (Stream<Path> old = Files.list(OUTPUT)) {
                for (Path file : old.filter(path -> path.toString().endsWith(".md")).toList()) {
                    Files.delete(file);
                }
            }
            for (var file : expected.entrySet()) {
                Files.writeString(OUTPUT.resolve(file.getKey()), file.getValue(), StandardCharsets.UTF_8);
            }
        }

        assertThat(committed()).as("docs/diagrams/erd is out of date; regenerate it with SOCIETIX_ERD_WRITE=true")
                .isEqualTo(expected);
    }

    private static Map<String, String> committed() throws IOException {
        Map<String, String> files = new TreeMap<>();
        if (!Files.isDirectory(OUTPUT)) {
            return files;
        }
        try (Stream<Path> list = Files.list(OUTPUT)) {
            for (Path file : list.filter(path -> path.toString().endsWith(".md")).toList()) {
                files.put(file.getFileName().toString(), Files.readString(file, StandardCharsets.UTF_8));
            }
        }
        return files;
    }

    private static String render(String module, List<String> tables, Schema schema) {
        List<String> own = tables.stream().sorted().toList();
        TreeSet<String> foreign = new TreeSet<>();
        List<String> relations = new ArrayList<>();
        for (ForeignKey key : schema.foreignKeys()) {
            if (!own.contains(key.table())) {
                continue;
            }
            if (!own.contains(key.target())) {
                foreign.add(key.target());
            }
            boolean optional = key.columns().stream()
                    .anyMatch(column -> !"tenant_id".equals(column) && schema.nullable(key.table(), column));
            relations.add("    %s %s %s : \"%s\"".formatted(
                    key.table(), optional ? "}o--o|" : "}o--||", key.target(), String.join(", ", key.columns())));
        }

        StringBuilder out = new StringBuilder();
        out.append("# ERD: ").append(module).append("\n\n");
        out.append("<!-- Generated by backend/src/test/java/com/societix/ErdDiagramIT.java from the Flyway migrations. "
                + "Do not edit by hand. -->\n\n");
        out.append("Tables: ").append(own.stream().map(t -> "`" + t + "`").collect(Collectors.joining(", ")))
                .append(".");
        if (!foreign.isEmpty()) {
            out.append(" Tables of other modules are shown without columns: ")
                    .append(foreign.stream().map(t -> "`" + t + "`").collect(Collectors.joining(", ")))
                    .append(".");
        }
        out.append("\n\n```mermaid\nerDiagram\n");
        for (String table : own) {
            out.append("    ").append(table).append(" {\n");
            for (Column column : schema.columns().get(table)) {
                out.append("        ").append(column.type()).append(' ').append(column.name());
                String keys = schema.keys(table, column.name());
                if (!keys.isEmpty()) {
                    out.append(' ').append(keys);
                }
                out.append('\n');
            }
            out.append("    }\n");
        }
        relations.stream().sorted().distinct().forEach(relation -> out.append(relation).append('\n'));
        out.append("```\n");
        return out.toString();
    }

    private record Column(String name, String type, boolean nullable) {}

    private record ForeignKey(String name, String table, List<String> columns, String target) {}

    private record Schema(
            Map<String, List<Column>> columns,
            Map<String, Map<String, TreeSet<String>>> keyMarks,
            List<ForeignKey> foreignKeys) {

        boolean nullable(String table, String column) {
            return columns.get(table).stream().anyMatch(c -> c.name().equals(column) && c.nullable());
        }

        String keys(String table, String column) {
            TreeSet<String> marks = keyMarks.getOrDefault(table, Map.of()).getOrDefault(column, new TreeSet<>());
            // Mermaid lists key markers as PK, FK, UK.
            return Stream.of("PK", "FK", "UK").filter(marks::contains).collect(Collectors.joining(", "));
        }

        static Schema read(Statement statement) throws SQLException {
            Map<String, List<Column>> columns = new TreeMap<>();
            try (ResultSet rows = statement.executeQuery("""
                    SELECT c.table_name, c.column_name,
                           CASE WHEN c.data_type = 'ARRAY' THEN substr(c.udt_name, 2) || '[]' ELSE c.udt_name END AS type,
                           c.is_nullable = 'YES' AS nullable
                    FROM information_schema.columns c
                    JOIN information_schema.tables t
                      ON t.table_schema = c.table_schema AND t.table_name = c.table_name
                    WHERE c.table_schema = 'public' AND t.table_type = 'BASE TABLE'
                      AND c.table_name <> 'flyway_schema_history'
                    ORDER BY c.table_name, c.ordinal_position
                    """)) {
                while (rows.next()) {
                    columns.computeIfAbsent(rows.getString("table_name"), ignored -> new ArrayList<>())
                            .add(new Column(rows.getString("column_name"), rows.getString("type"),
                                    rows.getBoolean("nullable")));
                }
            }
            Map<String, Map<String, TreeSet<String>>> marks = new TreeMap<>();
            List<ForeignKey> foreignKeys = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery("""
                    SELECT con.conname, con.contype, src.relname AS table_name, dst.relname AS target,
                           array_to_string(ARRAY(
                               SELECT a.attname FROM unnest(con.conkey) WITH ORDINALITY AS k(attnum, position)
                               JOIN pg_attribute a ON a.attrelid = con.conrelid AND a.attnum = k.attnum
                               ORDER BY k.position), ',') AS columns
                    FROM pg_constraint con
                    JOIN pg_class src ON src.oid = con.conrelid
                    JOIN pg_namespace ns ON ns.oid = src.relnamespace
                    LEFT JOIN pg_class dst ON dst.oid = con.confrelid
                    WHERE ns.nspname = 'public' AND con.contype IN ('p', 'f', 'u')
                      AND src.relname <> 'flyway_schema_history'
                    ORDER BY src.relname, con.conname
                    """)) {
                while (rows.next()) {
                    String table = rows.getString("table_name");
                    List<String> keyColumns = List.of(rows.getString("columns").split(","));
                    String mark = switch (rows.getString("contype")) {
                        case "p" -> "PK";
                        case "f" -> "FK";
                        default -> "UK";
                    };
                    for (String column : keyColumns) {
                        marks.computeIfAbsent(table, ignored -> new TreeMap<>())
                                .computeIfAbsent(column, ignored -> new TreeSet<>())
                                .add(mark);
                    }
                    if ("FK".equals(mark)) {
                        foreignKeys.add(new ForeignKey(
                                rows.getString("conname"), table, keyColumns, rows.getString("target")));
                    }
                }
            }
            return new Schema(columns, marks, foreignKeys);
        }
    }
}
