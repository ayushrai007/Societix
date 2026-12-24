# Societix Gate for Android tablets

This app covers SOC-120, SOC-121 and SOC-122. It uses Firebase phone sign-in, encrypted
on-device SQLite, and the backend gate sync and decision APIs.

## Run locally

1. Install Node 26, Java and the Android SDK. Connect a tablet or launch an Android emulator.
2. Register `com.societix.gate` in the backend's Firebase project. Configure Phone Auth and
   the signing certificate fingerprints. Save its Android config outside source control.
3. Run the backend with PostgreSQL, Redis, Firebase and the outbox poller. Use an HTTPS API URL.
4. In `mobile/gate`, run `npm ci`, then
   `SOCIETIX_GOOGLE_SERVICES_FILE=/absolute/path/to/google-services.json EXPO_PUBLIC_API_URL=https://your-api npm run android`.
   The native Firebase and SQLCipher modules require a development build.
5. Sign in online with an approved guard and let the flat directory sync once. A Secretary can
   create the flat and approve its resident and occupancy using SOC-14. Search by flat label or wing.

## Device acceptance checklist

- Record the tablet model, Android version, and app build. Select a cached flat and save a check-in
  in airplane mode. Time several check-ins from tapping **Save check-in** to the saved confirmation.
  Record the number of attempts and the median and slowest times against the 1.5-second target.
- Force-stop and relaunch offline. Confirm the same flat can still be found and the check-in is
  still listed. Reconnect and verify both approved occupants can see the request.
- Approve or deny as one occupant. Confirm the guard receives the decision and the request is
  removed for the other occupant. On the next visit, confirm the opposite decision also works.
- Simulate an interrupted upload and a guard shift after reconnection. Verify the next guard can
  upload pending records and an exact replay creates no second notification.
- For a separate offline check-in, change the flat's active occupants on the server before reconnecting.
  Confirm the stale attempt sends no notification. Use **Review and retry** to confirm the refreshed
  flat, then verify the saved visit syncs without re-entry and each current occupant is notified once.
- Record the device results in the SOC-120, SOC-121, and SOC-122 task records.

Run `npm run check` and `npm test` here. From `backend`, run
`./mvnw -Dtest=ModularityTest -Dit.test=GateOperationsIT verify` with Java 25 and Docker.
The Node tests exercise the same store code with real SQLite. The checklist verifies the native
SQLCipher and Firebase behavior.

## Rollout

The gate migration is V18. Coordinate shared database rollout after V17. If V18 is applied while V17 is still unapplied and
unshipped, assign the accounting-period migration the next free version above the applied migrations. The tablet retains a
separate encrypted store per society across guard handoffs. Guards must connect to sign out
because Firebase requires connectivity for the next sign-in.

The older draft used individual resident IDs and a separate local store. If a development tablet
has data from that draft, sync it against its matching backend before upgrading. The flat-based
app uses a new store and never silently reassigns old visits to a flat.

A changed occupancy invalidates a cached routing version. Use **Review and retry** on the saved
check-in after verifying the visitor is still expected by the current occupants. If the tablet
time is wrong, correct it first. The retry keeps the original visit and links to the rejected
operation. If the flat is unavailable, the original remains visible. Scheduled visitor-data
redaction and purging are tracked in SOC-141 and are required before production rollout.

## M4 review changes and pilot timing

Choose the tablet's entry point when starting its first shift. A new guard signs in online before a
handover. Once a shift is established, a guard can restart and record check-ins offline. The resident
approval and fallback decisions need the network. The tablet keeps expired pending check-ins without
their names so a reconnect can still deliver the visit history. It clears expired names while
offline and rejects a pull that would restore a name it has already cleared.

Use a Google Pixel Tablet as the reference device for the pilot. This build has **0 cached passes**.
Measure at least 100 local walk-in saves in airplane mode, from pressing **Save check-in** to the
on-screen saved acknowledgement, and report the p95 against 1.5 seconds. SOC-123 adds the scan-to-local
decision path; repeat the benchmark with the pilot's actual pass cache once that path exists.
Record the device build, database size and sample count alongside the result in ADR-0009. Include
interrupted push, duplicate operations, guard handover, clock skew and host quiet hours in the pilot.
