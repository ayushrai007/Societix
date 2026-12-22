package com.societix.platform.notification;

import com.societix.platform.BadRequestException;
import com.societix.platform.identity.domain.ApprovedResidentDirectory;
import com.societix.platform.identity.domain.TenantSql;
import java.sql.Timestamp;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Each resident's preferred notification channel, scoped to one society (SOC-160).
 *
 * <p>The preference is the first rung a notification is sent on; SOC-31's handler then follows its
 * escalation order from that rung. A resident who has not chosen gets {@link #DEFAULT_CHANNEL}, the
 * first rung of that order, so the whole ladder stays available to them. Only an approved resident
 * of the society can set a preference, and only for themselves (the caller passes the verified token
 * {@code userId}).
 *
 * <p>Only a channel whose provider can send right now ({@link NotificationChannel#available()}) can be
 * chosen. If a chosen provider later becomes unavailable, {@link #firstAvailableChannel(String)} moves
 * delivery to the next available channel on the route, and to the first available channel of the
 * escalation order when none is left on the route, so a notice is never queued on a channel that
 * cannot send.
 */
@Service
public class ResidentChannelPreferences {

    /** In-app: the first rung of the SOC-31 escalation order (in-app, WhatsApp, SMS). */
    public static final String DEFAULT_CHANNEL = NotificationChannel.IN_APP;

    private final JdbcTemplate jdbcTemplate;
    private final TenantSql tenantSql;
    private final ApprovedResidentDirectory residents;
    private final Set<String> supportedChannels;
    private final Map<String, NotificationChannel> channelsByKey;

    public ResidentChannelPreferences(
            JdbcTemplate jdbcTemplate,
            TenantSql tenantSql,
            ApprovedResidentDirectory residents,
            List<NotificationChannel> channels) {
        this.jdbcTemplate = jdbcTemplate;
        this.tenantSql = tenantSql;
        this.residents = residents;
        this.supportedChannels =
                channels.stream().map(NotificationChannel::channelKey).collect(Collectors.toUnmodifiableSet());
        this.channelsByKey = channels.stream()
                .collect(Collectors.toUnmodifiableMap(NotificationChannel::channelKey, channel -> channel));
    }

    /** Every registered channel, available or not. */
    public Set<String> supportedChannels() {
        return supportedChannels;
    }

    /** The channels a resident may choose now: those whose provider can send, in escalation order. */
    public List<String> availableChannels() {
        return NotificationChannel.ESCALATION_ORDER.stream().filter(this::isAvailable).toList();
    }

    public boolean isAvailable(String channelKey) {
        NotificationChannel channel = channelsByKey.get(channelKey);
        return channel != null && channel.available();
    }

    /**
     * The channel delivery should start on for a resident who prefers {@code preferredChannel}: the
     * preference itself when it can send, otherwise the next available channel after it on the SOC-31
     * route, otherwise the first available channel of the whole escalation order.
     *
     * @throws IllegalStateException if no channel can send at all
     */
    public String firstAvailableChannel(String preferredChannel) {
        List<String> route = NotificationChannel.ESCALATION_ORDER.contains(preferredChannel)
                ? NotificationChannel.routeFrom(preferredChannel)
                : List.of();
        return route.stream()
                .filter(this::isAvailable)
                .findFirst()
                .or(() -> availableChannels().stream().findFirst())
                .orElseThrow(() -> new IllegalStateException("No notification channel can send"));
    }

    /** The resident's stored preference, or the default when none is stored. */
    @Transactional
    public ChannelPreference preferenceOf(UUID societyId, UUID residentId) {
        tenantSql.setTenant(societyId);
        return stored(societyId, residentId)
                .orElseGet(() -> new ChannelPreference(
                        residentId, DEFAULT_CHANNEL, true, null, isAvailable(DEFAULT_CHANNEL)));
    }

    /**
     * How each resident is reached: their preferred channel (or the default) and the available channel
     * delivery starts on. Runs in the caller's transaction so a notice fan-out reads preferences and
     * enqueues events atomically.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<UUID, ResidentDelivery> deliveryChannels(UUID societyId, Collection<UUID> residentIds) {
        Map<UUID, ResidentDelivery> deliveries = new LinkedHashMap<>();
        preferredChannels(societyId, residentIds).forEach((residentId, preferred) ->
                deliveries.put(residentId, new ResidentDelivery(preferred, firstAvailableChannel(preferred))));
        return deliveries;
    }

    /** Preferred channel per resident, with the default for residents who have not chosen. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<UUID, String> preferredChannels(UUID societyId, Collection<UUID> residentIds) {
        tenantSql.setTenant(societyId);
        Map<UUID, String> stored = new HashMap<>();
        jdbcTemplate.query(
                "SELECT resident_id, channel_key FROM resident_notification_preference WHERE tenant_id = ?",
                row -> {
                    stored.put(row.getObject("resident_id", UUID.class), row.getString("channel_key"));
                },
                societyId);
        Map<UUID, String> preferred = new LinkedHashMap<>();
        for (UUID residentId : residentIds) {
            String channel = stored.get(residentId);
            preferred.put(residentId, channel != null && supportedChannels.contains(channel) ? channel : DEFAULT_CHANNEL);
        }
        return preferred;
    }

    /**
     * Stores the resident's own preference.
     *
     * @throws BadRequestException if the channel is unknown, or its provider cannot send right now
     * @throws AccessDeniedException if the caller is not an approved resident of the society
     */
    @Transactional
    public ChannelPreference setPreference(UUID societyId, UUID residentId, String channelKey) {
        if (channelKey == null || !supportedChannels.contains(channelKey)) {
            throw new BadRequestException(
                    "Invalid notification preference",
                    "channel must be one of " + supportedChannels.stream().sorted().toList(),
                    "SOC-400-NOTIFICATION-PREFERENCE");
        }
        if (!isAvailable(channelKey)) {
            throw new BadRequestException(
                    "Notification channel unavailable",
                    "channel " + channelKey + " cannot deliver messages yet; choose one of " + availableChannels(),
                    "SOC-400-NOTIFICATION-CHANNEL-UNAVAILABLE");
        }
        tenantSql.setTenant(societyId);
        if (!residents.isApprovedResident(societyId, residentId)) {
            throw new AccessDeniedException("Only an approved resident can set a notification preference");
        }
        jdbcTemplate.update(
                """
                INSERT INTO resident_notification_preference (tenant_id, resident_id, channel_key, updated_at)
                VALUES (?, ?, ?, now())
                ON CONFLICT (tenant_id, resident_id)
                DO UPDATE SET channel_key = EXCLUDED.channel_key, updated_at = EXCLUDED.updated_at
                """,
                societyId,
                residentId,
                channelKey);
        return stored(societyId, residentId).orElseThrow();
    }

    private Optional<ChannelPreference> stored(UUID societyId, UUID residentId) {
        return jdbcTemplate.query(
                        """
                        SELECT channel_key, updated_at FROM resident_notification_preference
                        WHERE tenant_id = ? AND resident_id = ?
                        """,
                        (row, index) -> new ChannelPreference(
                                residentId,
                                row.getString("channel_key"),
                                false,
                                row.getObject("updated_at", Timestamp.class).toInstant(),
                                isAvailable(row.getString("channel_key"))),
                        societyId,
                        residentId)
                .stream()
                .findFirst();
    }
}
