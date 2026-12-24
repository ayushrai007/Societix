package com.societix.platform.society.api;

import com.societix.platform.identity.domain.Role;
import com.societix.platform.society.internal.SocietyOnboardingService;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/societies")
public class SocietyController {

    private final SocietyOnboardingService onboarding;

    public SocietyController(SocietyOnboardingService onboarding) {
        this.onboarding = onboarding;
    }

    @PostMapping
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).PLATFORM_ADMIN.name())")
    public ResponseEntity<SocietyResponse> create(
            @Valid @RequestBody CreateSocietyRequest request) {
        SocietyResponse response = SocietyResponse.from(onboarding.onboard(request));
        return ResponseEntity.created(URI.create("/api/v1/societies/" + response.id())).body(response);
    }

    /**
     * Reads one society: any society for a platform administrator, otherwise only the caller's own
     * verified society. Every other id returns {@code 404}, so ids reveal nothing (SOC-54).
     */
    @GetMapping("/{id}")
    public SocietyResponse get(@PathVariable UUID id, Authentication authentication) {
        boolean platformAdmin = authentication.getAuthorities().stream()
                .anyMatch(authority -> Role.PLATFORM_ADMIN.authority().equals(authority.getAuthority()));
        return onboarding.find(id, platformAdmin)
                .map(SocietyResponse::from)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society was not found"));
    }
}
