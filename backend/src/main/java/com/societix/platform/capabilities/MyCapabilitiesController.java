package com.societix.platform.capabilities;

import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The actions the caller may use, so the app can hide the rest (SOC-51). The answer comes from the
 * same annotations that guard the endpoints, so it cannot promise an action the server refuses.
 */
@RestController
public class MyCapabilitiesController {

    private final CapabilityCatalog catalog;

    public MyCapabilitiesController(CapabilityCatalog catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/api/v1/me/capabilities")
    public MyCapabilities myCapabilities(Authentication authentication) {
        List<String> roles = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(authority -> authority.startsWith("ROLE_"))
                .map(authority -> authority.substring("ROLE_".length()))
                .sorted()
                .toList();
        return new MyCapabilities(roles, catalog.allowedActions(authentication));
    }

    public record MyCapabilities(List<String> roles, List<String> actions) {}
}
