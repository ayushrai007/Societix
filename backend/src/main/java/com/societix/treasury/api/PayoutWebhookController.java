package com.societix.treasury.api;

import com.societix.treasury.domain.PayoutConflictException;
import com.societix.treasury.domain.PayoutNotFoundException;
import com.societix.treasury.domain.PayoutRequestException;
import com.societix.treasury.internal.PayoutLifecycleService;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Payment-aggregator callbacks for payouts (SOC-111). The provider signs the raw body with
 * HMAC-SHA256 under its secret; there is no user token. The society comes from the payout the
 * callback names, never from the request.
 */
@RestController
public class PayoutWebhookController {

    static final String SIGNATURE_HEADER = "X-Societix-Payout-Signature";

    private final PayoutLifecycleService lifecycle;

    public PayoutWebhookController(PayoutLifecycleService lifecycle) {
        this.lifecycle = lifecycle;
    }

    @PostMapping("/webhooks/payouts/{provider}")
    public ResponseEntity<Map<String, Object>> receive(
            @PathVariable String provider,
            @RequestHeader(value = SIGNATURE_HEADER, required = false) String signature,
            @RequestBody(required = false) byte[] body) {
        try {
            PayoutLifecycleService.ProviderOutcome outcome =
                    lifecycle.receive(provider, body == null ? new byte[0] : body, signature);
            return ResponseEntity.ok(Map.of(
                    "outcome", outcome.outcome(),
                    "payoutId", outcome.payoutId().toString(),
                    "replay", outcome.replay()));
        } catch (PayoutLifecycleService.InvalidSignatureException exception) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        } catch (PayoutNotFoundException exception) {
            return ResponseEntity.notFound().build();
        } catch (PayoutRequestException exception) {
            return ResponseEntity.badRequest().body(Map.of("detail", exception.getMessage()));
        } catch (PayoutConflictException exception) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("detail", exception.getMessage()));
        }
    }
}
