package com.societix.copilot.api;

import com.societix.copilot.internal.CopilotAnswerService;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.tenancy.RequestTenantContext;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Copilot answers (SOC-181): a plain-English question in, a grounded answer with citations out, or a
 * fallback of the retrieved passages. The society and the roles come only from the verified token, and
 * the same members who may search the knowledge index may ask.
 */
@RestController
@RequestMapping("/api/v1/copilot")
public class CopilotAnswerController {

    private final CopilotAnswerService answers;

    public CopilotAnswerController(CopilotAnswerService answers) {
        this.answers = answers;
    }

    public record AnswerRequest(String question) {}

    public record CitationResponse(int index, String sourceKind, UUID sourceId, String sourceRef, String title,
                                   Integer version, LocalDate effectiveFrom, Integer chunkOrdinal, String excerpt,
                                   String excerptSha256, String template, Map<String, String> parameters) {}

    public record FiguresResponse(String template, Map<String, String> parameters, List<String> columns,
                                  List<Map<String, Object>> rows, boolean truncated) {}

    public record TimingResponse(long deadlineMillis, long elapsedMillis) {}

    public record AnswerResponse(UUID id, String status, String answer, String message, String reason,
                                 String handoff, List<CitationResponse> citations, FiguresResponse figures,
                                 TimingResponse timing) {}

    @PostMapping(path = "/answers", consumes = "application/json")
    @PreAuthorize(KnowledgeSearchController.MEMBERS)
    public AnswerResponse answer(@AuthenticationPrincipal Jwt jwt, Authentication authentication,
                                 @RequestBody(required = false) AnswerRequest request) {
        CopilotAnswerService.Answer answer = answers.answer(RequestTenantContext.require(),
                UUID.fromString(jwt.getClaimAsString("userId")), roles(authentication),
                request == null ? null : request.question());
        return new AnswerResponse(answer.id(), answer.status().name(), answer.answer(), answer.message(),
                answer.reason() == null ? null : answer.reason().name(), answer.handoff(),
                answer.citations().stream().map(CopilotAnswerController::citation).toList(),
                answer.figures() == null ? null : new FiguresResponse(answer.figures().template(),
                        answer.figures().parameters(), answer.figures().columns(), answer.figures().rows(),
                        answer.figures().truncated()),
                new TimingResponse(answer.deadline().toMillis(), answer.elapsed().toMillis()));
    }

    private static CitationResponse citation(CopilotAnswerService.Citation citation) {
        return new CitationResponse(citation.index(), citation.sourceKind(), citation.sourceId(),
                citation.sourceRef(), citation.title(), citation.version(), citation.effectiveFrom(),
                citation.chunkOrdinal(), citation.excerpt(), citation.excerptSha256(), citation.template(),
                citation.parameters());
    }

    /** The caller's society roles from the verified token. */
    private static Set<Role> roles(Authentication authentication) {
        Set<Role> roles = EnumSet.noneOf(Role.class);
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            String name = authority.getAuthority();
            if (name != null && name.startsWith("ROLE_")) {
                Optional<Role> role = Role.fromClaim(name.substring("ROLE_".length()));
                role.ifPresent(roles::add);
            }
        }
        return roles;
    }
}
