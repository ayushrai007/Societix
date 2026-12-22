package com.societix.platform.settings.internal;

import com.societix.platform.BadRequestException;
import com.societix.platform.settings.SettingKey;
import com.societix.platform.settings.SocietySettings.Value;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/society/settings")
public class SocietySettingController {

    private final SocietySettingService settings;

    SocietySettingController(SocietySettingService settings) {
        this.settings = settings;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('SECRETARY', 'TREASURER', 'AUDITOR')")
    public SettingsResponse list() {
        return new SettingsResponse(settings.list(RequestTenantContext.require()).stream()
                .map(SettingResponse::from).toList(), null);
    }

    @PutMapping("/{key}")
    @PreAuthorize("hasAnyRole('SECRETARY', 'TREASURER')")
    public SettingResponse update(@PathVariable String key, @AuthenticationPrincipal Jwt jwt,
                                  @Valid @RequestBody UpdateSetting request) {
        return SettingResponse.from(settings.update(RequestTenantContext.require(),
                UUID.fromString(jwt.getClaimAsString("userId")), SettingKey.fromKey(key),
                request.value(), request.version()));
    }

    public record UpdateSetting(@NotNull JsonNode value, @NotNull JsonNode expectedVersion) {
        long version() {
            if (!expectedVersion.isIntegralNumber() || !expectedVersion.canConvertToLong()
                    || expectedVersion.longValue() < 0) {
                throw new BadRequestException("Validation failed", "expectedVersion must be a nonnegative integer",
                        "SOC-400-VALIDATION");
            }
            return expectedVersion.longValue();
        }
    }

    public record SettingsResponse(List<SettingResponse> items, String nextCursor) {}

    public record SettingResponse(String key, JsonNode value, long version, JsonNode defaultValue,
                                  String schema, String writeRole, UUID updatedBy, Instant updatedAt) {
        static SettingResponse from(Value stored) {
            SettingKey key = SettingKey.fromKey(stored.key());
            return new SettingResponse(stored.key(), stored.value(), stored.version(), key.defaultValue(),
                    key.schema(), key.writeRole().name(), stored.updatedBy(), stored.updatedAt());
        }
    }
}
