package com.societix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.societix.SocietyFixtures.Member;
import com.societix.platform.society.internal.SocietyOnboardingService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * SOC-7: the OpenAPI contract and its drift checks. {@code docs/api/openapi.json} and
 * {@code docs/api/endpoints.md} are generated; run this test with {@code SOCIETIX_OPENAPI_WRITE=true}
 * to write them again after an endpoint or a shape changes.
 */
@SpringBootTest(properties = "societix.outbox.poller.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class OpenApiContractIT {

    private static final String SERVED_AT = "/api/v1/openapi.json";
    private static final String VERSIONED = "/api/v1/";
    private static final Path API_PAGES = Path.of("../docs/api");
    private static final Path CONTRACT = API_PAGES.resolve("openapi.json");
    private static final Path INDEX = API_PAGES.resolve("endpoints.md");
    private static final Path PLANNED = API_PAGES.resolve("planned-endpoints.txt");
    private static final boolean WRITE = "true".equals(System.getenv("SOCIETIX_OPENAPI_WRITE"));
    private static final String HOW_TO_UPDATE = "; run OpenApiContractIT with SOCIETIX_OPENAPI_WRITE=true";
    /** Served on purpose outside the versioned API, so not in the contract. */
    private static final List<String> OUTSIDE_THE_CONTRACT =
            List.of("/health", "/webhooks/", "/files/local/", "/error");
    private static final List<String> METHODS = List.of("GET", "POST", "PUT", "PATCH", "DELETE");
    private static final String METHOD = "(?:GET|POST|PUT|PATCH|DELETE)";
    private static final String PATH = "(/api/v1/[A-Za-z0-9_{}/.:-]*)";
    /** {@code GET /api/v1/x}, {@code GET, POST /api/v1/x} and {@code GET/POST /api/v1/x} in prose. */
    private static final Pattern NAMED_IN_PROSE = Pattern.compile("\\b(" + METHOD + "(?:[,/ ]+" + METHOD + ")*) " + PATH);
    /** {@code | GET | /api/v1/x |} in a table, with or without backticks. */
    private static final Pattern NAMED_IN_TABLE = Pattern.compile("\\|\\s*`?(" + METHOD + ")`?\\s*\\|\\s*`?" + PATH);
    private static final JsonMapper SORTED = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();

    private final MockMvc mockMvc;
    private final SocietyFixtures fixtures;
    private final RequestMappingHandlerMapping mappings;

    @Autowired
    OpenApiContractIT(MockMvc mockMvc, SocietyOnboardingService onboarding, JdbcTemplate jdbcTemplate,
                      JsonMapper jsonMapper, PlatformTransactionManager transactionManager,
                      @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings) {
        this.mockMvc = mockMvc;
        this.mappings = mappings;
        this.fixtures = new SocietyFixtures(onboarding, jdbcTemplate, jsonMapper, transactionManager);
    }

    /** One method and path, such as {@code GET /api/v1/units/{unitId}}. */
    private record Endpoint(String method, String path) implements Comparable<Endpoint> {
        @Override
        public int compareTo(Endpoint other) {
            int byPath = path.compareTo(other.path);
            return byPath != 0 ? byPath : Integer.compare(METHODS.indexOf(method), METHODS.indexOf(other.method));
        }

        /** Whether a path written in a page, with or without parameter names, is this endpoint. */
        boolean serves(String method, String writtenPath) {
            String pattern = Stream.of(path.split("\\{[^}]*}", -1)).map(Pattern::quote)
                    .reduce((left, right) -> left + "[^/]+" + right).orElseThrow();
            return this.method.equals(method) && writtenPath.replaceAll("\\{[^}]*}", "x").matches(pattern);
        }

        @Override
        public String toString() {
            return method + " " + path;
        }
    }

    // Acceptance: the running app publishes an OpenAPI document.
    @Test
    void theContractIsServedToSignedInCallersOnly() throws Exception {
        mockMvc.perform(get(SERVED_AT)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(SERVED_AT).with(fixtures.as(fixtures.member(fixtures.society(), "OWNER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").value("3.1.0"))
                .andExpect(jsonPath("$.info.title").value("Societix API"))
                .andExpect(jsonPath("$.components.securitySchemes.firebaseIdToken.scheme").value("bearer"));
    }

    // Acceptance: the document covers every shipped endpoint.
    @Test
    void everyVersionedEndpointIsInTheContract() throws Exception {
        Set<Endpoint> inContract = endpoints(served());
        Set<Endpoint> missing = new TreeSet<>();
        Set<String> unexpected = new TreeSet<>();
        mappings.getHandlerMethods().forEach((mapping, handler) -> {
            for (String path : mapping.getPathPatternsCondition().getPatternValues()) {
                if (path.startsWith(SERVED_AT)) {
                    continue;
                }
                if (!path.startsWith(VERSIONED)) {
                    if (OUTSIDE_THE_CONTRACT.stream().noneMatch(path::startsWith)) {
                        unexpected.add(path);
                    }
                    continue;
                }
                for (RequestMethod method : mapping.getMethodsCondition().getMethods()) {
                    Endpoint endpoint = new Endpoint(method.name(), path);
                    if (!inContract.contains(endpoint)) {
                        missing.add(endpoint);
                    }
                }
            }
        });
        assertThat(inContract).hasSizeGreaterThan(200);
        assertThat(missing).as("endpoints the application serves that the contract leaves out").isEmpty();
        assertThat(unexpected).as("paths outside /api/v1 that are not listed as deliberately outside the contract")
                .isEmpty();
    }

    // Acceptance: CI fails when an endpoint is added or changed without the contract changing.
    @Test
    void theCommittedContractMatchesTheControllers() throws Exception {
        String generated = SORTED.writeValueAsString(SORTED.readValue(served().toString(), Object.class)) + "\n";
        if (WRITE) {
            Files.writeString(CONTRACT, generated, StandardCharsets.UTF_8);
        }
        assertThat(Files.readString(CONTRACT, StandardCharsets.UTF_8))
                .as("docs/api/openapi.json differs from the controllers" + HOW_TO_UPDATE)
                .isEqualTo(generated);
    }

    // Acceptance: the docs/api endpoint tables are generated from the contract.
    @Test
    void theEndpointIndexIsGeneratedFromTheContract() throws Exception {
        String generated = index(served());
        if (WRITE) {
            Files.writeString(INDEX, generated, StandardCharsets.UTF_8);
        }
        assertThat(Files.readString(INDEX, StandardCharsets.UTF_8))
                .as("docs/api/endpoints.md differs from the contract" + HOW_TO_UPDATE)
                .isEqualTo(generated);
    }

    // Acceptance: the docs/api endpoint tables are checked against the contract.
    @Test
    void anEndpointNamedInAnApiPageIsInTheContractOrListedAsPlanned() throws Exception {
        Set<Endpoint> inContract = endpoints(served());
        List<Endpoint> planned = planned();
        Set<String> unknown = new TreeSet<>();
        for (Map.Entry<String, Set<Endpoint>> page : namedInPages().entrySet()) {
            for (Endpoint named : page.getValue()) {
                boolean built = inContract.stream().anyMatch(endpoint -> endpoint.serves(named.method(), named.path()));
                boolean isPlanned = planned.stream().anyMatch(endpoint -> endpoint.serves(named.method(), named.path()));
                if (!built && !isPlanned) {
                    unknown.add(page.getKey() + ": " + named);
                }
            }
        }
        assertThat(unknown).as("endpoints a docs/api page names that are neither in the contract nor in"
                + " docs/api/planned-endpoints.txt").isEmpty();
        // A planned endpoint that has been built must leave the list, so the list cannot hide drift.
        assertThat(planned.stream().filter(inContract::contains).toList())
                .as("endpoints in docs/api/planned-endpoints.txt that are now built; remove them from the list")
                .isEmpty();
    }

    private JsonNode served() throws Exception {
        Member member = fixtures.member(fixtures.society(), "OWNER");
        return fixtures.read(mockMvc.perform(get(SERVED_AT).with(fixtures.as(member))).andReturn().getResponse()
                .getContentAsString());
    }

    private static Set<Endpoint> endpoints(JsonNode contract) {
        Set<Endpoint> endpoints = new TreeSet<>();
        contract.get("paths").properties().forEach(path -> path.getValue().propertyNames().stream()
                .map(String::toUpperCase).filter(METHODS::contains)
                .forEach(method -> endpoints.add(new Endpoint(method, path.getKey()))));
        return endpoints;
    }

    /** The endpoint list, grouped by the first part of the path after {@code /api/v1/}. */
    private static String index(JsonNode contract) {
        Map<String, List<Endpoint>> groups = new TreeMap<>();
        for (Endpoint endpoint : endpoints(contract)) {
            String group = endpoint.path().substring(VERSIONED.length()).split("/")[0];
            groups.computeIfAbsent(group, key -> new ArrayList<>()).add(endpoint);
        }
        StringBuilder page = new StringBuilder("""
                # API endpoint index

                Every endpoint of the versioned API, generated from [openapi.json](openapi.json) by
                `OpenApiContractIT`. Do not edit by hand: run that test with `SOCIETIX_OPENAPI_WRITE=true`.
                Request and response shapes are in the contract; who may call what is in
                [capabilities.md](capabilities.md); the rules shared by all endpoints are in
                [conventions.md](conventions.md).
                """);
        groups.forEach((group, endpoints) -> {
            page.append("\n## ").append(group).append("\n\n| Method | Path | Operation |\n|---|---|---|\n");
            for (Endpoint endpoint : endpoints) {
                String operation = contract.get("paths").get(endpoint.path()).get(endpoint.method().toLowerCase())
                        .get("operationId").asString();
                page.append("| `").append(endpoint.method()).append("` | `").append(endpoint.path()).append("` | `")
                        .append(operation).append("` |\n");
            }
        });
        return page.toString();
    }

    /** Endpoints named in the hand-written pages of docs/api, by page. */
    private static Map<String, Set<Endpoint>> namedInPages() throws IOException {
        Map<String, Set<Endpoint>> named = new TreeMap<>();
        try (Stream<Path> pages = Files.list(API_PAGES)) {
            for (Path page : pages.filter(path -> path.toString().endsWith(".md") && !path.equals(INDEX)).toList()) {
                String text = Files.readString(page, StandardCharsets.UTF_8);
                Set<Endpoint> found = new TreeSet<>();
                for (Pattern pattern : List.of(NAMED_IN_PROSE, NAMED_IN_TABLE)) {
                    Matcher matcher = pattern.matcher(text);
                    while (matcher.find()) {
                        String path = matcher.group(2).replaceAll("[./]+$", "");
                        if (path.startsWith(SERVED_AT)) {
                            // The contract does not describe the endpoint that serves it.
                            continue;
                        }
                        METHODS.stream().filter(matcher.group(1)::contains)
                                .forEach(method -> found.add(new Endpoint(method, path)));
                    }
                }
                named.put(page.getFileName().toString(), found);
            }
        }
        return named;
    }

    /** One {@code METHOD /path} a line; {@code #} starts a comment. */
    private static List<Endpoint> planned() throws IOException {
        return Files.readAllLines(PLANNED, StandardCharsets.UTF_8).stream()
                .map(line -> line.replaceAll("#.*", "").strip()).filter(line -> !line.isEmpty())
                .map(line -> new Endpoint(line.split("\\s+")[0], line.split("\\s+")[1])).toList();
    }
}
