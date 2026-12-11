package com.societix.platform.notification.api;

import com.societix.platform.notification.ResidentChannelPreferences;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A resident reads and sets their own preferred notification channel (SOC-160). The society is the
 * request's verified society (SOC-13) and the resident is the token's {@code userId}; neither can be
 * chosen by the request body or path.
 */
@RestController
@RequestMapping("/api/v1/me/notification-preference")
public class NotificationPreferenceController {

    private final ResidentChannelPreferences preferences;

    public NotificationPreferenceController(ResidentChannelPreferences preferences) {
        this.preferences = preferences;
    }

    @GetMapping
    public NotificationPreferenceResponse get(@AuthenticationPrincipal Jwt jwt) {
        return NotificationPreferenceResponse.from(
                preferences.preferenceOf(RequestTenantContext.require(), userId(jwt)), preferences.supportedChannels());
    }

    @PutMapping
    public NotificationPreferenceResponse set(
            @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody NotificationPreferenceRequest request) {
        return NotificationPreferenceResponse.from(
                preferences.setPreference(RequestTenantContext.require(), userId(jwt), request.channel()),
                preferences.supportedChannels());
    }

    private static UUID userId(Jwt jwt) {
        String claim = jwt == null ? null : jwt.getClaimAsString("userId");
        if (claim == null) {
            throw new AccessDeniedException("A verified society user is required");
        }
        try {
            return UUID.fromString(claim);
        } catch (IllegalArgumentException exception) {
            throw new AccessDeniedException("A verified society user is required");
        }
    }
}
