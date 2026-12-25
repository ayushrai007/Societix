package com.societix.platform.identity.api;

import com.societix.platform.identity.internal.UnitAdministrationService;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Blocks, towers, wings and phases of the Secretary's society (SOC-18). */
@RestController
@RequestMapping("/api/v1/blocks")
@PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
public class BlockController {

    private final UnitAdministrationService units;

    public BlockController(UnitAdministrationService units) {
        this.units = units;
    }

    /** A society has few blocks, so they come in one page with no cursor. */
    @GetMapping
    public CursorPage<BlockResponse> list() {
        return new CursorPage<>(units.blocks(RequestTenantContext.require()), null);
    }

    @PostMapping
    public ResponseEntity<BlockResponse> create(@Valid @RequestBody BlockRequest request) {
        BlockResponse block = units.createBlock(RequestTenantContext.require(), request);
        return ResponseEntity.created(URI.create("/api/v1/blocks/" + block.blockId() + "/units")).body(block);
    }

    @GetMapping("/{blockId}/units")
    public CursorPage<UnitResponse> units(@PathVariable UUID blockId) {
        return new CursorPage<>(units.unitsInBlock(RequestTenantContext.require(), blockId), null);
    }
}
