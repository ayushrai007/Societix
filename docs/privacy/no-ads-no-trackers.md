# No ads, no trackers

Societix earns by subscription. It does not show advertising, track residents or sell to them.
This page states the rule and lists what the build refuses. Ticket: SOC-140. Rule: DNC-01 in the
[comparison review](../reviews/nobrokerhood-comparison-changes.md).

## The rule

- **No advertising.** No Societix app shows an advertisement or loads an advertising SDK.
- **No tracking.** No Societix app loads a third-party analytics, session-recording or
  crash-reporting SDK. Usage figures come from Societix's own API and database.
- **No cross-selling.** Transactional and governance flows (bills, payments, receipts, reminders,
  gate entries, tickets, notices, meetings and votes) carry no promotion for Societix or for anyone
  else. A reminder asks for the dues and nothing more.
- **No tenant data on third-party surfaces** (DNC-07). Dashboards read Societix's own API, and
  reports are role-checked downloads.

## How it is enforced

`scripts/tracker-check/check.mjs` runs on every pull request, as the `tracker-check` job in
`.github/workflows/ci.yml`. It fails the build when it finds any of these:

| Where it looks | What fails |
|---|---|
| `package.json` | A blocked package in any dependency field |
| `package-lock.json` | A blocked package anywhere in the install tree, unless it is on the allowed list below |
| `pom.xml`, `*.gradle`, `*.gradle.kts` | A blocked `group:artifact` |
| Source files (HTML, JavaScript, TypeScript, CSS, Java, Kotlin, XML, YAML, properties) | A blocked host, or an import of a blocked package |

It skips `node_modules`, build output, `docs` and its own folder, because those name the blocked
SDKs without shipping them.

Run it locally from the repository root:

```bash
node scripts/tracker-check/check.mjs
node --test scripts/tracker-check/
```

A pattern is an exact name, or a prefix when it ends in `*`. The lists live in
`scripts/tracker-check/blocklist.json`; a test fails if an entry there is missing from this page.

## Blocked packages (npm)

| Kind | Packages |
|---|---|
| Advertising | `react-native-google-mobile-ads`, `@react-native-firebase/admob`, `expo-ads-*`, `react-native-admob*`, `react-native-fbads`, `react-native-applovin-max`, `react-native-ironsource*` |
| Tracking and analytics | `@react-native-firebase/analytics`, `@firebase/analytics*`, `@react-native-firebase/perf`, `@firebase/performance*`, `@react-native-firebase/crashlytics`, `@firebase/crashlytics`, `expo-firebase-analytics`, `expo-tracking-transparency`, `react-native-fbsdk*`, `expo-facebook`, `@segment/*`, `analytics-node`, `mixpanel*`, `@amplitude/*`, `amplitude-js`, `posthog-*`, `@sentry/*`, `sentry-expo`, `@bugsnag/*`, `@datadog/*`, `newrelic*`, `@hotjar/*`, `@microsoft/clarity`, `@fullstory/*`, `logrocket*`, `@smartlook/*`, `react-ga*`, `react-gtm-module`, `react-facebook-pixel` |
| Marketing and engagement | `react-native-appsflyer`, `react-native-adjust`, `react-native-branch`, `clevertap-react-native`, `react-native-moengage*`, `react-native-webengage`, `@braze/*`, `react-native-onesignal`, `onesignal-*`, `@react-native-firebase/in-app-messaging`, `@react-native-firebase/remote-config`, `react-native-singular`, `react-native-kochava-tracker` |

## Blocked libraries (Maven and Gradle)

| Kind | Libraries |
|---|---|
| Advertising | `com.google.android.gms:play-services-ads*`, `com.google.firebase:firebase-ads`, `com.facebook.android:audience-network-sdk`, `com.applovin:*`, `com.unity3d.ads:*`, `com.ironsource.sdk:*`, `com.inmobi.monetization:*` |
| Tracking and analytics | `com.google.firebase:firebase-analytics*`, `com.google.firebase:firebase-crashlytics*`, `com.google.firebase:firebase-perf*`, `com.google.android.gms:play-services-analytics`, `com.google.android.gms:play-services-measurement*`, `com.facebook.android:facebook-android-sdk`, `com.facebook.android:facebook-core`, `com.segment.analytics.*:*`, `com.mixpanel*:*`, `com.amplitude:*`, `com.posthog*:*`, `io.sentry:*`, `com.bugsnag:*`, `com.newrelic.agent.*:*`, `com.datadoghq:*` |
| Marketing and engagement | `com.appsflyer:*`, `com.adjust.sdk:*`, `io.branch.sdk.android:*`, `com.clevertap.android:*`, `com.moengage:*`, `com.webengage:*`, `com.braze:*`, `com.onesignal:*`, `com.google.firebase:firebase-inappmessaging*`, `com.google.firebase:firebase-config*` |

## Blocked hosts

| Kind | Hosts |
|---|---|
| Advertising | `googlesyndication.com`, `doubleclick.net`, `googleadservices.com`, `adservice.google.com`, `amazon-adsystem.com` |
| Tracking and analytics | `googletagmanager.com`, `google-analytics.com`, `analytics.google.com`, `connect.facebook.net`, `facebook.com/tr`, `clarity.ms`, `hotjar.com`, `cdn.segment.com`, `api.segment.io`, `mixpanel.com`, `amplitude.com`, `posthog.com`, `fullstory.com`, `logrocket.com`, `sentry.io` |
| Marketing and engagement | `snap.licdn.com`, `ads-twitter.com`, `appsflyer.com`, `clevertap-prod.com`, `moengage.com`, `onesignal.com` |

## Allowed

Societix uses Firebase for phone sign-in only: `@react-native-firebase/app` and
`@react-native-firebase/auth` in the gate app, and the Firebase Admin SDK in the backend to verify
tokens. Neither sends usage data.

These blocked packages may appear in a lockfile, only because another package bundles them. They
must never be a direct dependency, and importing one fails the build.

| Package | Arrives with | Why it is allowed |
|---|---|---|
| `@firebase/analytics*` | `firebase` | The firebase JavaScript package bundles every Firebase product and is pulled in by @react-native-firebase/app. Societix imports only Firebase Auth; the import scan fails the build if any analytics module is imported. |
| `@firebase/performance*` | `firebase` | Bundled by the firebase JavaScript package; never imported. The import scan enforces this. |
| `@firebase/crashlytics` | `firebase` | Bundled by the firebase JavaScript package; never imported. The import scan enforces this. |

## Changing the lists

- **To block something new:** add it to `blocklist.json` with a category and add it to the table
  above, in the same pull request.
- **To allow something:** this needs a privacy review and two approvals, like any change to
  security rules. Record the reason in `blocklist.json` and in the Allowed table.
