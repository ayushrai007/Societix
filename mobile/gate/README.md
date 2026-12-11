# Societix Gate for Android tablets

This app covers SOC-120, SOC-121 and SOC-122. It uses Firebase phone sign-in, an encrypted
on-device SQLite operation log, and the backend gate sync and decision APIs.

## Run locally

1. Install Node 26, Java and the Android SDK. Connect an Android tablet or launch an Android emulator.
2. Register `com.societix.gate` with the same Firebase project as the backend. Configure Phone Auth and
   the signing certificate fingerprints. Save its Android config outside source control.
3. Start the backend with its PostgreSQL, Redis, Firebase and outbox configuration. Expose it to the
   tablet at an HTTPS URL.
4. From `mobile/gate`, run `npm ci`, then
   `SOCIETIX_GOOGLE_SERVICES_FILE=/absolute/path/to/google-services.json EXPO_PUBLIC_API_URL=https://your-api npm run android`.
   The native Firebase and SQLCipher modules require a development build.
5. Sign in once online with an approved `GUARD` account. The resident view shows the resident ID to
   enter at the gate when exercising the draft. Do not approve the gate flow until SOC-14 supplies
   flat routing and the offline directory.

## Verify

- Save a visitor in airplane mode. Force-stop the app, relaunch while offline, and confirm the
  visitor is still listed. Measure from tapping **Save check-in** to the saved confirmation on the
  target tablet. The target is under 1.5 seconds.
- Reconnect the tablet and verify the resident can see the visitor and approve or deny. The result
  appears on the gate tablet after sync.
- Run `npm run check` and `npm test` here. Run
  `./mvnw -Dtest=ModularityTest -Dit.test=GateOperationsIT verify` from `backend` with Java 25 and Docker.

The sync protocol retains unacknowledged local operations and retries them. The server accepts exact
replays, rejects changed content under a reused operation ID, and uses HLC then operation ID to
resolve competing check-ins for one visit. A resident decision is immutable and can be replayed
with the same value. Visitor names are absent from the outbox and notification payloads. Scheduled
redaction and purging of visitor data must be integrated with SOC-141 before production rollout.

The PostgreSQL migration is V16. Apply any earlier reserved migrations before V16 on shared
databases. The Node tests use real SQLite to exercise the same store code across a close and
reopen. The device checklist also verifies the native SQLCipher and Firebase configuration.

A tablet keeps one encrypted store per society. An online shift handoff keeps the previous
guard's pending check-ins available to the next guard. Offline sign-out is blocked because
Firebase requires connectivity for the next sign-in. The previous, per-account development
database format is separate from the society store. Sync any data from the old draft before
installing this version on a development device.
