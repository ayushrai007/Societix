package com.societix.assets.api;

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.OptBoolean;
import com.societix.assets.internal.Assets;
import com.societix.assets.internal.Assets.Asset;
import com.societix.assets.internal.Assets.Category;
import com.societix.assets.internal.Assets.Details;
import com.societix.assets.internal.Assets.Status;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.web.ExpectedVersion;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The asset register (SOC-260), in the request's verified society. Dates are whole days
 * ({@code 2026-12-25}) and money is in minor units (paise).
 */
@RestController
@RequestMapping("/api/v1")
public class AssetController {

    private static final String WRITERS =
            "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'FACILITY_MANAGER')";
    private static final String READERS =
            "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'FACILITY_MANAGER', 'AUDITOR')";

    private final Assets assets;
    private final IdempotentCommands idempotent;

    public AssetController(Assets assets, IdempotentCommands idempotent) {
        this.assets = assets;
        this.idempotent = idempotent;
    }

    @GetMapping("/asset-categories")
    @PreAuthorize(READERS)
    public CursorPage<Category> categories() {
        return new CursorPage<>(assets.categories(RequestTenantContext.require()), null);
    }

    @GetMapping("/asset-categories/{categoryId}")
    @PreAuthorize(READERS)
    public Category category(@PathVariable UUID categoryId) {
        return assets.category(RequestTenantContext.require(), categoryId);
    }

    @PostMapping("/asset-categories")
    @PreAuthorize(WRITERS)
    public ResponseEntity<Category> createCategory(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody NewCategory request) {
        UUID tenant = RequestTenantContext.require();
        return idempotent.run(tenant, "POST /api/v1/asset-categories", idempotencyKey, List.of(actor(jwt), request),
                Category.class, () -> {
                    Category category = assets.createCategory(tenant, request.name(), request.parentId());
                    return ResponseEntity.created(URI.create("/api/v1/asset-categories/" + category.id())).body(category);
                });
    }

    @GetMapping("/assets")
    @PreAuthorize(READERS)
    public CursorPage<Asset> list(@RequestParam(required = false) Status status,
            @RequestParam(required = false) UUID categoryId, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit, Authentication authentication) {
        CursorPage<Asset> page = assets.page(RequestTenantContext.require(), status, categoryId, Cursors.decode(cursor),
                Cursors.limit(limit));
        return canReadFinance(authentication) ? page : page.map(Asset::withoutFinance);
    }

    /** One asset with its history, including a retired one. */
    @GetMapping("/assets/{assetId}")
    @PreAuthorize(READERS)
    public Asset get(@PathVariable UUID assetId, Authentication authentication) {
        return visible(authentication, assets.get(RequestTenantContext.require(), assetId));
    }

    @PostMapping("/assets")
    @PreAuthorize(WRITERS)
    public ResponseEntity<Asset> create(@AuthenticationPrincipal Jwt jwt, Authentication authentication,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody NewAsset request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = actor(jwt);
        Details details = request.details();
        requireFinanceAccess(authentication, details, Set.of());
        return idempotent.run(tenant, "POST /api/v1/assets", idempotencyKey, List.of(actor, request), Asset.class,
                () -> {
                    Asset asset = visible(authentication, assets.create(tenant, actor, details));
                    return ResponseEntity.created(URI.create("/api/v1/assets/" + asset.id())).body(asset);
                });
    }

    @PatchMapping("/assets/{assetId}")
    @PreAuthorize(WRITERS)
    public Asset update(@AuthenticationPrincipal Jwt jwt, Authentication authentication, @PathVariable UUID assetId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch, @Valid @RequestBody AssetChange request) {
        Set<String> clear = request.clearFields() == null ? Set.of() : request.clearFields();
        Details details = request.details();
        requireFinanceAccess(authentication, details, clear);
        return visible(authentication, assets.update(RequestTenantContext.require(), actor(jwt), assetId,
                ExpectedVersion.of(request.expectedVersion(), ifMatch), details, clear, request.note()));
    }

    @PostMapping("/assets/{assetId}/retire")
    @PreAuthorize(WRITERS)
    public Asset retire(@AuthenticationPrincipal Jwt jwt, Authentication authentication, @PathVariable UUID assetId,
                        @Valid @RequestBody(required = false) Retirement request) {
        return visible(authentication, assets.retire(RequestTenantContext.require(), actor(jwt), assetId,
                request == null ? null : request.retiredOn(), request == null ? null : request.note()));
    }

    private static Asset visible(Authentication authentication, Asset asset) {
        return canReadFinance(authentication) ? asset : asset.withoutFinance();
    }

    private static boolean canReadFinance(Authentication authentication) {
        return committee(authentication) || authentication.getAuthorities().stream()
                .anyMatch(a -> Role.AUDITOR.authority().equals(a.getAuthority()));
    }

    private static boolean committee(Authentication authentication) {
        return authentication.getAuthorities().stream().anyMatch(a ->
                Role.COMMITTEE_ROLES.stream().anyMatch(role -> role.authority().equals(a.getAuthority())));
    }

    private static void requireFinanceAccess(Authentication authentication, Details details, Set<String> clear) {
        if (!committee(authentication) && (details.purchaseCostMinor() != null || details.depreciationRateBps() != null
                || details.fixedAssetAccountId() != null || clear.contains("purchaseCostMinor")
                || clear.contains("depreciationRateBps") || clear.contains("fixedAssetAccountId"))) {
            throw new AccessDeniedException("Only the committee can change asset financial fields");
        }
    }

    private static UUID actor(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("userId"));
    }

    public record NewCategory(@NotBlank @Size(max = 80) String name, UUID parentId) {}

    public record NewAsset(
            @NotNull UUID categoryId, @NotBlank @Size(max = 120) String name, UUID parentAssetId,
            @Size(max = 80) String make, @Size(max = 80) String model, @Size(max = 80) String serialNo,
            @Size(max = 120) String locationLabel, UUID vendorId, UUID amcContractId, @DateOnly LocalDate purchasedOn,
            @PositiveOrZero @Digits(integer = 18, fraction = 0) BigDecimal purchaseCostMinor, @DateOnly LocalDate warrantyUntil,
            @Min(0) @Max(10000) Integer depreciationRateBps, Long fixedAssetAccountId, Status status) {
        Details details() {
            return new Details(parentAssetId, categoryId, name, make, model, serialNo, locationLabel, vendorId,
                    amcContractId, purchasedOn, minor(purchaseCostMinor), warrantyUntil, depreciationRateBps,
                    fixedAssetAccountId, status);
        }
    }

    /** Every field but {@code expectedVersion} is optional; a field left out keeps its value. */
    public record AssetChange(
            @PositiveOrZero Long expectedVersion, UUID categoryId,
            @Size(max = 120) @Pattern(regexp = "(?s).*\\S.*", message = "must not be blank") String name,
            UUID parentAssetId, @Size(max = 80) String make, @Size(max = 80) String model,
            @Size(max = 80) String serialNo, @Size(max = 120) String locationLabel, UUID vendorId, UUID amcContractId,
            @DateOnly LocalDate purchasedOn, @PositiveOrZero @Digits(integer = 18, fraction = 0) BigDecimal purchaseCostMinor, @DateOnly LocalDate warrantyUntil,
            @Min(0) @Max(10000) Integer depreciationRateBps, Long fixedAssetAccountId, Status status,
            Set<@NotNull String> clearFields, @Size(max = 500) String note) {
        Details details() {
            return new Details(parentAssetId, categoryId, name, make, model, serialNo, locationLabel, vendorId,
                    amcContractId, purchasedOn, minor(purchaseCostMinor), warrantyUntil, depreciationRateBps,
                    fixedAssetAccountId, status);
        }
    }

    /** A whole number of paise. A fractional amount is refused by validation before this is called. */
    private static Long minor(BigDecimal amount) {
        return amount == null ? null : amount.longValueExact();
    }

    public record Retirement(@DateOnly LocalDate retiredOn, @Size(max = 500) String note) {}

    /** A whole day such as {@code 2026-12-25}. A value with a time of day is refused, not truncated. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.FIELD, ElementType.RECORD_COMPONENT, ElementType.PARAMETER})
    @JacksonAnnotationsInside
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "uuuu-MM-dd", lenient = OptBoolean.FALSE)
    @interface DateOnly {}
}
