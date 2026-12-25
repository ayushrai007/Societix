package com.societix.platform.notification.internal;

import com.societix.platform.paging.CursorPage;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The caller's in-app inbox (SOC-32). Every approved member has one in each society. Read markers are
 * idempotent by nature, so they take neither {@code expectedVersion} nor an {@code Idempotency-Key}.
 */
@RestController
@RequestMapping("/api/v1/me/notifications")
public class ResidentInboxController {

    private final ResidentInbox inbox;

    public ResidentInboxController(ResidentInbox inbox) {
        this.inbox = inbox;
    }

    @GetMapping
    public CursorPage<InboxNotificationResponse> list(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit,
            @RequestParam(defaultValue = "false") boolean unread) {
        return inbox.list(resident(jwt), cursor, limit, unread);
    }

    @GetMapping("/unread-count")
    public UnreadCount unreadCount(@AuthenticationPrincipal Jwt jwt) {
        return new UnreadCount(inbox.unreadCount(resident(jwt)));
    }

    @PostMapping("/{notificationId}/read")
    public InboxNotificationResponse markRead(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID notificationId) {
        return inbox.markRead(resident(jwt), notificationId);
    }

    @PostMapping("/read-all")
    public MarkedRead markAllRead(@AuthenticationPrincipal Jwt jwt) {
        return new MarkedRead(inbox.markAllRead(resident(jwt)));
    }

    /** The resident is the identity of the verified token, which the membership filter has checked. */
    private static UUID resident(Jwt jwt) {
        String userId = jwt.getClaimAsString("userId");
        if (userId == null) {
            throw new AccessDeniedException("The token has no Societix identity");
        }
        return UUID.fromString(userId);
    }

    public record UnreadCount(long unreadCount) {}

    public record MarkedRead(int markedRead) {}
}
