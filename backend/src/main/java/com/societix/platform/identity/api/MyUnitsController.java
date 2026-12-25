package com.societix.platform.identity.api;

import com.societix.platform.authorization.UnitAccess;
import com.societix.platform.identity.internal.MyUnitsService;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.tenancy.RequestTenantContext;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The caller's own units and what they may do with each (SOC-19). A unit they have no relationship to
 * is not found. Later {@code /me/units/{unitId}/...} endpoints (dues, visitors, tickets) check the
 * same policy for their purpose.
 */
@RestController
@RequestMapping("/api/v1/me/units")
public class MyUnitsController {

    private final MyUnitsService myUnits;

    public MyUnitsController(MyUnitsService myUnits) {
        this.myUnits = myUnits;
    }

    /** A member relates to few units, so they come in one page with no cursor. */
    @GetMapping
    public CursorPage<UnitAccess> list(@AuthenticationPrincipal Jwt jwt) {
        return new CursorPage<>(myUnits.myUnits(RequestTenantContext.require(), identity(jwt)), null);
    }

    @GetMapping("/{unitId}")
    public UnitAccess get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID unitId) {
        return myUnits.myUnit(RequestTenantContext.require(), identity(jwt), unitId);
    }

    private static UUID identity(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("userId"));
    }
}
