package com.societix.copilot.internal;

import com.societix.copilot.domain.QueryParameter;
import com.societix.copilot.domain.QueryRefusal;
import com.societix.copilot.domain.QueryTemplate;
import com.societix.platform.BadRequestException;
import com.societix.platform.error.ForbiddenException;
import com.societix.platform.identity.domain.Role;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The copilot's only way to read data (SOC-182). A request names a {@link QueryTemplate} and gives
 * its parameters as values; it can't carry SQL. Anything else is refused, logged and answered with a
 * fixed message that never repeats the request.
 */
@Service
public class CopilotQueryService {

    private static final Set<String> FIELDS = Set.of("template", "parameters");

    private final JsonMapper json;
    private final CopilotQueryRunner runner;
    private final CopilotQueryLog log;

    CopilotQueryService(JsonMapper json, CopilotQueryRunner runner, CopilotQueryLog log) {
        this.json = json;
        this.runner = runner;
        this.log = log;
    }

    public record Answer(QueryTemplate template, List<Map<String, Object>> rows, boolean truncated) {}

    /** The templates any of {@code roles} may run, in declaration order. */
    public List<QueryTemplate> templates(Set<Role> roles) {
        return Arrays.stream(QueryTemplate.values()).filter(template -> template.allows(roles)).toList();
    }

    public Answer run(UUID tenant, UUID identity, Set<Role> roles, String body) {
        return run(tenant, identity, roles, body, null);
    }

    /**
     * {@link #run(UUID, UUID, Set, String)}, with the template's statement and its {@code copilot_query_log}
     * row (answered or refused) cut off by the server at {@code deadline} when one is given. A query cut off
     * that way, or whose row could not be written in time, is not logged as answered and returns no rows:
     * it throws a {@code DataAccessException} for which {@link StatementTimeout#isTimeout} is true.
     */
    public Answer run(UUID tenant, UUID identity, Set<Role> roles, String body, Deadline deadline) {
        JsonNode request = parse(tenant, identity, body, deadline);
        for (String field : request.propertyNames()) {
            if (!FIELDS.contains(field)) {
                throw refuse(tenant, identity, null, QueryRefusal.UNKNOWN_FIELD, body, deadline,
                        "Only template and parameters may be given");
            }
        }
        JsonNode name = request.get("template");
        QueryTemplate template = name != null && name.isString() ? QueryTemplate.named(name.stringValue()) : null;
        if (template == null) {
            throw refuse(tenant, identity, null, QueryRefusal.UNKNOWN_TEMPLATE, body, deadline,
                    "No such query template");
        }
        if (!template.allows(roles)) {
            log.refused(tenant, identity, template, QueryRefusal.ROLE_NOT_ALLOWED, body, deadline);
            throw new ForbiddenException();
        }
        List<Object> arguments = arguments(tenant, identity, template, request.get("parameters"), body, deadline);
        CopilotQueryRunner.Result result = runner.run(tenant, template, arguments, deadline);
        log.answered(tenant, identity, template, body, result.rows().size(), deadline);
        return new Answer(template, result.rows(), result.truncated());
    }

    private JsonNode parse(UUID tenant, UUID identity, String body, Deadline deadline) {
        try {
            JsonNode request = body == null || body.isBlank() ? null : json.readTree(body);
            if (request != null && request.isObject()) {
                return request;
            }
        } catch (JacksonException malformed) {
            // Refused below; the parser's message may quote the body, so it is not passed on.
        }
        throw refuse(tenant, identity, null, QueryRefusal.MALFORMED_REQUEST, body, deadline,
                "The body must be a JSON object");
    }

    private List<Object> arguments(UUID tenant, UUID identity, QueryTemplate template, JsonNode given, String body,
                                   Deadline deadline) {
        if (given != null && !given.isNull() && !given.isObject()) {
            throw refuse(tenant, identity, template, QueryRefusal.MALFORMED_REQUEST, body, deadline,
                    "parameters must be a JSON object");
        }
        if (given != null && given.isObject()) {
            for (String parameter : given.propertyNames()) {
                if (template.parameters().stream().noneMatch(known -> known.name().equals(parameter))) {
                    throw refuse(tenant, identity, template, QueryRefusal.UNKNOWN_PARAMETER, body, deadline,
                            "The template does not take that parameter");
                }
            }
        }
        List<Object> arguments = new ArrayList<>();
        for (QueryParameter parameter : template.parameters()) {
            JsonNode value = given == null || !given.isObject() ? null : given.get(parameter.name());
            if (value == null || value.isNull()) {
                if (parameter.required()) {
                    throw refuse(tenant, identity, template, QueryRefusal.MISSING_PARAMETER, body, deadline,
                            parameter.name() + " is required");
                }
                arguments.add(null);
                arguments.add(null);
                continue;
            }
            if (!value.isString()) {
                throw refuse(tenant, identity, template, QueryRefusal.INVALID_PARAMETER, body, deadline,
                        parameter.name() + " must be a string");
            }
            Object parsed;
            try {
                parsed = parameter.parse(value.stringValue());
            } catch (IllegalArgumentException invalid) {
                throw refuse(tenant, identity, template, QueryRefusal.INVALID_PARAMETER, body, deadline,
                        invalid.getMessage());
            }
            arguments.add(parsed);
            if (parameter.type() == QueryParameter.Type.CHOICE) {
                arguments.add(parsed);
            }
        }
        if (arguments.size() >= 2 && arguments.get(0) instanceof LocalDate from
                && arguments.get(1) instanceof LocalDate to && from.isAfter(to)) {
            throw refuse(tenant, identity, template, QueryRefusal.INVALID_PARAMETER, body, deadline,
                    "from must be on or before to");
        }
        return arguments;
    }

    private BadRequestException refuse(UUID tenant, UUID identity, QueryTemplate template, QueryRefusal refusal,
                                       String body, Deadline deadline, String detail) {
        log.refused(tenant, identity, template, refusal, body, deadline);
        return new BadRequestException("Copilot query refused", refusal.name() + ": " + detail, "COPILOT-QUERY");
    }
}
