package com.societix.copilot.api;

import com.societix.copilot.internal.KnowledgeIndexService;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.tenancy.RequestTenantContext;
import java.util.List;
import java.util.Optional;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Knowledge search (SOC-180): the chunks most similar to a question, from the caller's society and the
 * shared HELP corpus, limited to the source kinds the caller's roles may read. The society and the
 * roles come only from the verified token.
 */
@RestController
@RequestMapping("/api/v1/copilot/knowledge")
public class KnowledgeSearchController {

    private static final String ROLE = "T(com.societix.platform.identity.domain.Role).";
    /** Any approved member of the society; the membership filter has already checked the token. */
    static final String MEMBERS = "hasAnyRole(" + ROLE + "SECRETARY.name(), " + ROLE + "TREASURER.name(), "
            + ROLE + "COMMITTEE_MEMBER.name(), " + ROLE + "OWNER.name(), " + ROLE + "TENANT.name(), " + ROLE
            + "GUARD.name(), " + ROLE + "AUDITOR.name())";

    private final KnowledgeIndexService knowledge;

    public KnowledgeSearchController(KnowledgeIndexService knowledge) {
        this.knowledge = knowledge;
    }

    @GetMapping("/search")
    @PreAuthorize(MEMBERS)
    public KnowledgeSearchResponse search(
            @RequestParam(name = "q", defaultValue = "") String query,
            @RequestParam(defaultValue = "5") int limit) {
        return KnowledgeSearchResponse.of(
                knowledge.search(RequestTenantContext.require(), callerRoles(), query, limit));
    }

    /** The caller's society roles from the verified token; each source kind admits only its readers. */
    private static List<Role> callerRoles() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null) {
            return List.of();
        }
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(authority -> authority.startsWith("ROLE_"))
                .map(authority -> Role.fromClaim(authority.substring("ROLE_".length())))
                .flatMap(Optional::stream)
                .toList();
    }
}
