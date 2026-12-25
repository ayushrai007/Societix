import assert from 'node:assert/strict';
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { loadBlocklist, matches, scan } from './check.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPOSITORY = join(HERE, '..', '..');

function project(files) {
    const root = mkdtempSync(join(tmpdir(), 'tracker-check-'));
    for (const [path, content] of Object.entries(files)) {
        mkdirSync(dirname(join(root, path)), { recursive: true });
        writeFileSync(join(root, path), typeof content === 'string' ? content : JSON.stringify(content));
    }
    return root;
}

function pom(groupId, artifactId) {
    return `<project><dependencies><dependency>
        <groupId>${groupId}</groupId>
        <artifactId>${artifactId}</artifactId>
    </dependency></dependencies></project>`;
}

// Acceptance: a known tracker dependency makes the build fail.
test('a tracker in package.json is reported', () => {
    const root = project({ 'app/package.json': { dependencies: { '@react-native-firebase/analytics': '27.2.0' } } });
    const [violation] = scan(root);
    assert.equal(violation.category, 'tracking');
    assert.match(violation.detail, /@react-native-firebase\/analytics/);
});

test('an ad SDK in devDependencies is reported', () => {
    const root = project({ 'package.json': { devDependencies: { 'react-native-google-mobile-ads': '1.0.0' } } });
    assert.equal(scan(root)[0].category, 'ads');
});

test('a marketing SDK in a Maven build is reported', () => {
    const root = project({ 'backend/pom.xml': pom('com.clevertap.android', 'clevertap-android-sdk') });
    const [violation] = scan(root);
    assert.equal(violation.category, 'marketing');
    assert.match(violation.detail, /com\.clevertap\.android:clevertap-android-sdk/);
});

test('a tracker in a Gradle build is reported', () => {
    const root = project({ 'android/app/build.gradle': "implementation 'com.google.firebase:firebase-analytics-ktx:21.0.0'" });
    assert.equal(scan(root).length, 1);
});

test('a tracker script on a web page is reported', () => {
    const root = project({ 'index.html': '<script src="https://www.googletagmanager.com/gtag/js?id=G-1"></script>' });
    assert.match(scan(root)[0].detail, /googletagmanager\.com/);
});

test('a blocked package that only the lockfile installs is reported', () => {
    const root = project({
        'package-lock.json': { packages: { '': {}, 'node_modules/a/node_modules/@sentry/core': {} } },
    });
    assert.match(scan(root)[0].detail, /@sentry\/core/);
});

test('a bundled package is allowed only while it is transitive and never imported', () => {
    const lock = direct => ({
        packages: { '': { dependencies: direct }, 'node_modules/@firebase/analytics': {}, 'node_modules/firebase': {} },
    });
    assert.deepEqual(scan(project({ 'package-lock.json': lock({ firebase: '12.0.0' }) })), []);
    assert.equal(scan(project({ 'package-lock.json': lock({ '@firebase/analytics': '1.0.0' }) })).length, 1);

    const imported = project({ 'src/track.ts': "import { getAnalytics } from 'firebase/analytics';" });
    assert.match(scan(imported)[0].detail, /imports firebase\/analytics/);
});

test('clean projects and allowed Firebase modules pass', () => {
    const root = project({
        'package.json': { dependencies: { '@react-native-firebase/auth': '27.2.0', react: '19.2.0' } },
        'backend/pom.xml': pom('org.springframework.boot', 'spring-boot-starter-webmvc'),
        'src/app.ts': "import auth from '@react-native-firebase/auth';\nimport { helper } from './analytics';",
        'node_modules/mixpanel/package.json': { dependencies: { mixpanel: '1.0.0' } },
    });
    assert.deepEqual(scan(root), []);
});

test('patterns match exactly, or by prefix when they end in a star', () => {
    assert.ok(matches('@segment/*', '@segment/analytics-next'));
    assert.ok(!matches('mixpanel', 'mixpanel-browser'));
    assert.ok(matches('com.appsflyer:*', 'com.appsflyer:af-android-sdk'));
    assert.ok(!matches('com.google.firebase:firebase-analytics*', 'com.google.firebase:firebase-auth'));
});

// Acceptance: the check runs on every PR.
test('the pull-request workflow runs the check and its tests', () => {
    const workflow = readFileSync(join(REPOSITORY, '.github', 'workflows', 'ci.yml'), 'utf8');
    assert.match(workflow, /pull_request:/);
    assert.match(workflow, /node scripts\/tracker-check\/check\.mjs/);
    assert.match(workflow, /node --test scripts\/tracker-check\/ /);
});

// Acceptance: the allowed and blocked lists are documented, and cover ad, tracking and marketing SDKs.
test('every blocked and allowed entry is documented', () => {
    const blocklist = loadBlocklist();
    const document = readFileSync(join(REPOSITORY, 'docs', 'privacy', 'no-ads-no-trackers.md'), 'utf8');
    const entries = [...blocklist.npm, ...blocklist.maven, ...blocklist.hosts, ...blocklist.allowedTransitive];
    const missing = entries.map(entry => entry.pattern).filter(pattern => !document.includes('`' + pattern + '`'));
    assert.deepEqual(missing, []);
    for (const list of [blocklist.npm, blocklist.maven, blocklist.hosts]) {
        assert.deepEqual([...new Set(list.map(entry => entry.category))].sort(), ['ads', 'marketing', 'tracking']);
    }
    assert.match(document, /no advertising/i);
    assert.match(document, /cross-selling/i);
});

test('the repository itself is clean', () => {
    assert.deepEqual(scan(REPOSITORY, loadBlocklist(), { exclude: [HERE] }), []);
});
