package com.societix.platform.notification.internal;

import com.societix.platform.notification.DeepLink;
import com.societix.platform.notification.NotificationChannel;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Persists an in-app inbox item. The unique event key makes delivery safe on replay. */
@Component
public class InAppNotificationChannel implements NotificationChannel {

    private final JdbcTemplate jdbcTemplate;

    public InAppNotificationChannel(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public String channelKey() {
        return NotificationChannel.IN_APP;
    }

    @Override
    public void send(UUID societyId, UUID residentId, String title, String body, UUID eventId) {
        send(societyId, residentId, title, body, eventId, null);
    }

    @Override
    public void send(UUID societyId, UUID residentId, String title, String body, UUID eventId, DeepLink link) {
        jdbcTemplate.execute((ConnectionCallback<Void>) connection -> {
            // The dispatch transaction is JPA-managed, but this adapter writes only through JDBC.
            // Use the same connection so rollback clears a PostgreSQL error without losing the receipt.
            Savepoint savepoint = openSavepoint(connection);
            try {
                jdbcTemplate.update("""
                        INSERT INTO resident_notification
                            (tenant_id, event_id, resident_id, title, body, resource_type, resource_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, event_id) DO NOTHING
                        """, societyId, eventId, residentId, title, body,
                        link == null ? null : link.resourceType(), link == null ? null : link.resourceId());
            } catch (DataAccessException failure) {
                if (savepoint != null) {
                    try {
                        connection.rollback(savepoint);
                    } catch (SQLException rollbackFailure) {
                        throw new IllegalStateException("Could not roll back inbox write", rollbackFailure);
                    }
                }
                throw failure;
            } finally {
                if (savepoint != null) {
                    try {
                        connection.releaseSavepoint(savepoint);
                    } catch (SQLException releaseFailure) {
                        throw new IllegalStateException("Could not release inbox savepoint", releaseFailure);
                    }
                }
            }
            return null;
        });
    }

    private Savepoint openSavepoint(Connection connection) {
        try {
            return connection.getAutoCommit() ? null : connection.setSavepoint();
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not establish inbox savepoint", failure);
        }
    }

}
