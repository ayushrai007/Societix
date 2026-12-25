package com.societix.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.platform.outbox.EventTypeDeclaration.Delivery;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

/**
 * Keeps the event type registry, the code that writes events and docs/api/events.md in step (SOC-24).
 * Declarations are found by scanning, so a new module's declarations are checked without editing this test.
 */
class EventTypeRegistryTest {

    private static final Path MAIN_SOURCES = Path.of("src/main/java");
    private static final Path EVENTS_DOC = Path.of("../docs/api/events.md");
    private static final Pattern STRING_CONSTANT =
            Pattern.compile("\\b([A-Z][A-Z0-9_]*)\\s*=\\s*\"([^\"]+)\"\\s*;");
    private static final Pattern CLASS_NAME = Pattern.compile("\\b(?:class|interface|record|enum)\\s+(\\w+)");

    @Test
    void everyTypeTheCodeWritesIsRegistered() throws IOException {
        EventTypeRegistry registry = mainRegistry();
        Map<String, String> writtenTypes = typesWrittenByMainCode();

        assertThat(writtenTypes).as("new OutboxEvent(...) calls found in src/main/java").isNotEmpty();
        writtenTypes.forEach((eventType, location) -> assertThat(registry.find(eventType))
                .as("%s writes %s, which no EventTypeDeclarations registers", location, eventType)
                .isPresent());
    }

    @Test
    void theRegistryMatchesTheEventsPage() throws IOException {
        Map<String, EventTypeDeclaration> documented = documentedTypes();
        Map<String, EventTypeDeclaration> registered = new TreeMap<>();
        mainRegistry().all().forEach(declaration -> registered.put(declaration.eventType(), declaration));

        assertThat(documented.keySet())
                .as("event types in the docs/api/events.md table")
                .containsExactlyElementsOf(registered.keySet());
        registered.forEach((eventType, declaration) -> assertThat(documented.get(eventType))
                .as("docs/api/events.md row for %s", eventType)
                .isEqualTo(declaration));
    }

    @Test
    void payoutEventsAreRecordsExceptTheHandOffToTheAggregator() {
        EventTypeRegistry registry = mainRegistry();

        assertThat(registry.require("treasury.payout.requested").delivery()).isEqualTo(Delivery.AUDIT_ONLY);
        assertThat(registry.require("treasury.payout.approved").delivery()).isEqualTo(Delivery.AUDIT_ONLY);
        assertThat(registry.require("treasury.payout.executed").delivery()).isEqualTo(Delivery.AUDIT_ONLY);
        assertThat(registry.require("treasury.payout.submitted").delivery()).isEqualTo(Delivery.CONSUMED);
        assertThat(registry.require("treasury.payout.submitted").consumers()).containsExactly("treasury-payout-provider-v1");
        for (String ending : List.of("rejected", "cancelled", "failed", "returned")) {
            assertThat(registry.require("treasury.payout." + ending).delivery()).isEqualTo(Delivery.AUDIT_ONLY);
        }
        assertThat(registry.require("platform.membership.claims.sync").delivery()).isEqualTo(Delivery.CONSUMED);
    }

    @Test
    void declarationsRejectUnclearDelivery() {
        assertThatThrownBy(() -> new EventTypeDeclaration("a.b", 1, "m", Delivery.CONSUMED, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EventTypeDeclaration("a.b", 1, "m", Delivery.AUDIT_ONLY, List.of("h")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EventTypeRegistry.of(
                        () -> List.of(EventTypeDeclaration.auditOnly("a.b", 1, "m")),
                        () -> List.of(EventTypeDeclaration.auditOnly("a.b", 1, "n"))))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> mainRegistry().require("societix.never.declared"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    static EventTypeRegistry mainRegistry() {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(EventTypeDeclarations.class));
        List<EventTypeDeclarations> declarations = new ArrayList<>();
        for (BeanDefinition candidate : scanner.findCandidateComponents("com.societix")) {
            String className = candidate.getBeanClassName();
            if (!Files.exists(MAIN_SOURCES.resolve(className.replace('.', '/') + ".java"))) {
                continue; // test-only declarations
            }
            try {
                Constructor<?> constructor = Class.forName(className).getDeclaredConstructor();
                constructor.setAccessible(true);
                declarations.add((EventTypeDeclarations) constructor.newInstance());
            } catch (ReflectiveOperationException exception) {
                throw new IllegalStateException("Cannot create " + className, exception);
            }
        }
        assertThat(declarations).as("EventTypeDeclarations in src/main/java").isNotEmpty();
        return new EventTypeRegistry(declarations);
    }

    /** Resolves the event type argument of every {@code new OutboxEvent(...)} in the main sources. */
    private static Map<String, String> typesWrittenByMainCode() throws IOException {
        Map<Path, String> sources = new HashMap<>();
        try (Stream<Path> files = Files.walk(MAIN_SOURCES)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                sources.put(file, Files.readString(file));
            }
        }
        Map<String, String> qualifiedConstants = new HashMap<>();
        Map<Path, Map<String, String>> localConstants = new HashMap<>();
        sources.forEach((file, source) -> {
            Matcher className = CLASS_NAME.matcher(source);
            String owner = className.find() ? className.group(1) : "";
            Map<String, String> local = new HashMap<>();
            Matcher constant = STRING_CONSTANT.matcher(source);
            while (constant.find()) {
                local.put(constant.group(1), constant.group(2));
                qualifiedConstants.put(owner + "." + constant.group(1), constant.group(2));
            }
            localConstants.put(file, local);
        });

        Map<String, String> written = new TreeMap<>();
        sources.forEach((file, source) -> {
            int index = source.indexOf("new OutboxEvent(");
            while (index >= 0) {
                String argument = secondArgument(source, index + "new OutboxEvent(".length());
                String eventType;
                if (argument.startsWith("\"")) {
                    eventType = argument.substring(1, argument.length() - 1);
                } else if (argument.contains(".")) {
                    eventType = qualifiedConstants.get(argument);
                } else {
                    eventType = localConstants.get(file).get(argument);
                }
                assertThat(eventType)
                        .as("%s: cannot resolve the event type argument '%s'; use a string literal or a "
                                + "string constant", file, argument)
                        .isNotNull();
                written.put(eventType, file.toString());
                index = source.indexOf("new OutboxEvent(", index + 1);
            }
        });
        return written;
    }

    private static String secondArgument(String source, int start) {
        int depth = 0;
        int argument = 0;
        StringBuilder current = new StringBuilder();
        for (int i = start; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                if (depth == 0) {
                    break;
                }
                depth--;
            } else if (c == ',' && depth == 0) {
                if (argument == 1) {
                    return current.toString().trim();
                }
                argument++;
                current.setLength(0);
                continue;
            }
            if (argument == 1) {
                current.append(c);
            }
        }
        return current.toString().trim();
    }

    /** Reads the registry table under "Event types and consumers" in docs/api/events.md. */
    private static Map<String, EventTypeDeclaration> documentedTypes() throws IOException {
        List<String> lines = Files.readAllLines(EVENTS_DOC);
        Map<String, EventTypeDeclaration> documented = new TreeMap<>();
        boolean inTable = false;
        for (String line : lines) {
            if (line.startsWith("| Event type | Schema version |")) {
                inTable = true;
                continue;
            }
            if (inTable && !line.startsWith("|")) {
                break; // the registry table ends at the first non-table line
            }
            if (!inTable || !line.startsWith("| `")) {
                continue;
            }
            String[] cells = line.substring(1, line.length() - 1).split("\\|");
            assertThat(cells).as("events.md row: %s", line).hasSize(6);
            String eventType = unquote(cells[0]);
            Set<String> consumers = new LinkedHashSet<>();
            Matcher key = Pattern.compile("\\(`([^`]+)`\\)").matcher(cells[4]);
            while (key.find()) {
                consumers.add(key.group(1));
            }
            documented.put(eventType, new EventTypeDeclaration(
                    eventType,
                    Integer.parseInt(cells[1].trim()),
                    unquote(cells[2]),
                    Delivery.valueOf(unquote(cells[5])),
                    List.copyOf(consumers)));
        }
        return documented;
    }

    private static String unquote(String cell) {
        return cell.trim().replace("`", "");
    }
}
