package com.societix.copilot.api;

import com.societix.copilot.domain.QueryParameter;
import com.societix.copilot.domain.QueryTemplate;
import com.societix.copilot.internal.CopilotQueryService;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.tenancy.RequestTenantContext;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The copilot's read path (SOC-182): it lists the query templates the caller may run and runs one.
 * The society is always the request's verified society (SOC-13).
 */
@RestController
@RequestMapping("/api/v1/copilot")
@PreAuthorize("isAuthenticated() and !hasRole('PLATFORM_ADMIN')")
public class CopilotQueryController {

    private final CopilotQueryService queries;

    public CopilotQueryController(CopilotQueryService queries) {
        this.queries = queries;
    }

    public record ParameterResponse(String name, String type, boolean required, List<String> choices) {}

    public record TemplateResponse(String name, String description, List<ParameterResponse> parameters,
                                   List<String> columns) {}

    public record TemplatesResponse(List<TemplateResponse> items) {}

    public record QueryResponse(String template, List<String> columns, List<Map<String, Object>> rows,
                                boolean truncated) {}

    @GetMapping("/query-templates")
    public TemplatesResponse templates(Authentication authentication) {
        RequestTenantContext.require();
        return new TemplatesResponse(queries.templates(roles(authentication)).stream()
                .map(CopilotQueryController::template).toList());
    }

    @PostMapping(path = "/queries", consumes = "application/json")
    public QueryResponse run(@AuthenticationPrincipal Jwt jwt, Authentication authentication,
                             @RequestBody(required = false) String body) {
        CopilotQueryService.Answer answer = queries.run(RequestTenantContext.require(),
                UUID.fromString(jwt.getClaimAsString("userId")), roles(authentication), body);
        return new QueryResponse(answer.template().name(), answer.template().columns(), answer.rows(),
                answer.truncated());
    }

    private static TemplateResponse template(QueryTemplate template) {
        return new TemplateResponse(template.name(), template.description(),
                template.parameters().stream().map(CopilotQueryController::parameter).toList(),
                template.columns());
    }

    private static ParameterResponse parameter(QueryParameter parameter) {
        return new ParameterResponse(parameter.name(), parameter.type().name(), parameter.required(),
                parameter.choices());
    }

    private static Set<Role> roles(Authentication authentication) {
        Set<Role> roles = EnumSet.noneOf(Role.class);
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            for (Role role : Role.values()) {
                if (role.authority().equals(authority.getAuthority())) {
                    roles.add(role);
                }
            }
        }
        return roles;
    }
}
