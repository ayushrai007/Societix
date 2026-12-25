package com.societix.platform.identity.api;

import com.societix.platform.identity.internal.MembershipService;
import com.societix.platform.paging.CursorPage;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Choosing which society the caller's token speaks for, and listing their societies (SOC-15). The
 * person is the verified token's subject; a society is accepted only where they hold an approved
 * membership, and is never taken from a request header or query parameter.
 */
@RestController
public class SessionController {

    private final MembershipService memberships;

    public SessionController(MembershipService memberships) {
        this.memberships = memberships;
    }

    @PostMapping("/api/v1/session/society")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public SelectedSocietyResponse selectSociety(
            @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody SelectSocietyRequest request) {
        return memberships.selectSociety(jwt.getSubject(), request.societyId());
    }

    /** A person belongs to few societies, so they come in one page with no cursor. */
    @GetMapping("/api/v1/me/memberships")
    public CursorPage<MyMembershipResponse> myMemberships(@AuthenticationPrincipal Jwt jwt) {
        return new CursorPage<>(memberships.myMemberships(jwt.getSubject()), null);
    }
}
