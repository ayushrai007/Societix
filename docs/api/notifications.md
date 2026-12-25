# Resident notification inbox

Every module notifies a resident through `NotificationService.notifyResident` (see
[events](events.md#notificationrequested)). An in-app notification lands in `resident_notification`,
one row per outbox event. This page covers how a resident reads it (SOC-32).

## Endpoints

All four act on the caller's own inbox in the request society. The resident is the verified token's
`userId`; the society is the one the membership filter bound. Neither comes from the request. A
notification of another resident or another society is not found (`404`).

| Endpoint | Result |
|---|---|
| `GET /api/v1/me/notifications?cursor&limit&unread=true` | `{"items": [...], "nextCursor": ...}`, newest first. `unread=true` lists only unread items. `limit` is 1 to 100, default 50. |
| `GET /api/v1/me/notifications/unread-count` | `{"unreadCount": 3}` |
| `POST /api/v1/me/notifications/{id}/read` | The notification, with `readAt` set. |
| `POST /api/v1/me/notifications/read-all` | `{"markedRead": 2}`: how many were unread. |

Each item:

```json
{
  "id": "uuid",
  "title": "Maintenance bill for December",
  "body": "Your bill of Rs 3,200 is due on 10 January.",
  "resourceType": "invoice",
  "resourceId": "uuid",
  "createdAt": "2026-12-20T09:15:00.123456Z",
  "readAt": null
}
```

`resourceType` and `resourceId` name the record the notification is about, or are both null. They
are never a URL: the app maps the type to a screen, so a notification cannot send a resident to an
outside site. A type is lower-case letters, digits and underscores, starting with a letter (at most
40 characters).

## Read state

- Marking a notification read is idempotent. Marking it again returns the first `readAt`;
  `read-all` again returns `markedRead: 0`. So the two commands take neither `expectedVersion` nor an
  `Idempotency-Key` (see [conventions](conventions.md#6-concurrency)).
- Once set, `read_at` never changes or clears; a database trigger keeps the first value.
- The runtime role may update only `read_at`. It cannot change the title, body or link, or delete a
  notification.

## Paging

Pages use a keyset on `(created_at, id)`, so an item that arrives while the resident pages does not
shift or repeat later pages. The cursor is opaque. Two indexes serve the full and unread lists.
