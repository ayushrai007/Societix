package com.societix.platform.identity.api;

import com.societix.platform.identity.internal.MemberPrivacyService;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** A resident's own privacy choices and the resident directory that applies everyone's (SOC-142). */
@RestController
public class MemberPrivacyController {

    private final MemberPrivacyService privacy;

    public MemberPrivacyController(MemberPrivacyService privacy) {
        this.privacy = privacy;
    }

    @GetMapping("/api/v1/me/privacy")
    public PrivacyChoicesResponse myChoices(@AuthenticationPrincipal Jwt jwt) {
        return privacy.myChoices(RequestTenantContext.require(), identity(jwt));
    }

    @PutMapping("/api/v1/me/privacy")
    public PrivacyChoicesResponse setChoices(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody PrivacyChoicesRequest request) {
        return privacy.setDirectoryPhone(RequestTenantContext.require(), identity(jwt), request.directoryPhone());
    }

    @GetMapping("/api/v1/directory")
    public CursorPage<DirectoryEntryResponse> directory(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) String text,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return privacy.directory(RequestTenantContext.require(), identity(jwt), text, Cursors.decode(cursor), Cursors.limit(limit));
    }

    private static UUID identity(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("userId"));
    }
}
