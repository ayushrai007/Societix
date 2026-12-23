#!/usr/bin/env node
// SOC-140: fails the build when an ad, tracking or marketing SDK appears in a Societix app.
// Rules and the reasons for each list: docs/privacy/no-ads-no-trackers.md.
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const SKIPPED_DIRECTORIES = new Set(['node_modules', '.git', 'target', 'build', 'dist', '.expo', '.gradle', 'docs']);
const MANIFESTS = new Set(['package.json', 'package-lock.json', 'pom.xml']);
const SOURCE_EXTENSIONS = /\.(html?|js|jsx|mjs|cjs|ts|tsx|css|java|kt|xml|gradle|kts|properties|ya?ml)$/;
const DEPENDENCY_FIELDS = ['dependencies', 'devDependencies', 'optionalDependencies', 'peerDependencies'];

export function loadBlocklist(path = join(HERE, 'blocklist.json')) {
    return JSON.parse(readFileSync(path, 'utf8'));
}

/** A pattern is an exact name, or a prefix when it ends in `*`. Maven patterns match `group:artifact`. */
export function matches(pattern, name) {
    if (pattern.includes(':')) {
        const [groupPattern, artifactPattern] = pattern.split(':');
        const [group, artifact = ''] = name.split(':');
        return matches(groupPattern, group) && matches(artifactPattern, artifact);
    }
    return pattern.endsWith('*') ? name.startsWith(pattern.slice(0, -1)) : name === pattern;
}

function firstMatch(entries, name) {
    return entries.find(entry => matches(entry.pattern, name));
}

function listFiles(root, excluded) {
    const files = [];
    const walk = directory => {
        for (const entry of readdirSync(directory, { withFileTypes: true })) {
            const path = join(directory, entry.name);
            if (entry.isDirectory()) {
                if (!SKIPPED_DIRECTORIES.has(entry.name) && !excluded.includes(resolve(path))) {
                    walk(path);
                }
            } else if (entry.isFile()) {
                files.push(path);
            }
        }
    };
    walk(root);
    return files;
}

function checkPackageJson(file, text, blocklist, report) {
    const manifest = JSON.parse(text);
    for (const field of DEPENDENCY_FIELDS) {
        for (const name of Object.keys(manifest[field] ?? {})) {
            const hit = firstMatch(blocklist.npm, name);
            if (hit) {
                report(file, `${field} lists ${name}`, hit);
            }
        }
    }
}

function checkPackageLock(file, text, blocklist, report) {
    const lock = JSON.parse(text);
    const names = new Set();
    for (const key of Object.keys(lock.packages ?? {})) {
        if (key.includes('node_modules/')) {
            names.add(key.slice(key.lastIndexOf('node_modules/') + 'node_modules/'.length));
        }
    }
    const direct = new Set(DEPENDENCY_FIELDS.flatMap(field => Object.keys(lock.packages?.['']?.[field] ?? {})));
    for (const name of names) {
        const hit = firstMatch(blocklist.npm, name);
        if (!hit) {
            continue;
        }
        // An allowance covers a package that only arrives inside another one; a direct dependency never qualifies.
        const allowed = !direct.has(name) && firstMatch(blocklist.allowedTransitive ?? [], name);
        if (!allowed) {
            report(file, `lockfile installs ${name}`, hit);
        }
    }
}

function checkCoordinates(file, text, blocklist, report) {
    const coordinates = new Set();
    for (const match of text.matchAll(/<groupId>\s*([^<\s]+)\s*<\/groupId>\s*<artifactId>\s*([^<\s]+)\s*<\/artifactId>/g)) {
        coordinates.add(`${match[1]}:${match[2]}`);
    }
    for (const match of text.matchAll(/["']([A-Za-z0-9_.-]+):([A-Za-z0-9_.-]+)(?::[^"']*)?["']/g)) {
        coordinates.add(`${match[1]}:${match[2]}`);
    }
    for (const coordinate of coordinates) {
        const hit = firstMatch(blocklist.maven, coordinate);
        if (hit) {
            report(file, `declares ${coordinate}`, hit);
        }
    }
}

function checkSource(file, text, blocklist, report) {
    for (const host of blocklist.hosts) {
        if (text.includes(host.pattern)) {
            report(file, `references ${host.pattern}`, host);
        }
    }
    const imports = /\b(?:from|import|require)\s*(?:\(\s*)?["']([^"'\n]+)["']/g;
    for (const match of text.matchAll(imports)) {
        const specifier = match[1];
        if (specifier.startsWith('.') || specifier.startsWith('/')) {
            continue;
        }
        const parts = specifier.split('/');
        const packageName = specifier.startsWith('@') ? parts.slice(0, 2).join('/') : parts[0];
        const hit = firstMatch(blocklist.npm, packageName)
            // `firebase/analytics` is the umbrella package's door to @firebase/analytics.
            ?? (parts[0] === 'firebase' && parts[1] ? firstMatch(blocklist.npm, `@firebase/${parts[1]}`) : undefined);
        if (hit) {
            report(file, `imports ${specifier}`, hit);
        }
    }
}

/** Returns one violation per blocked dependency, host or import found under `root`. */
export function scan(root, blocklist = loadBlocklist(), { exclude = [] } = {}) {
    const violations = [];
    const excluded = exclude.map(path => resolve(path));
    for (const file of listFiles(root, excluded)) {
        const name = file.split(sep).pop();
        const isManifest = MANIFESTS.has(name);
        const isGradle = /\.gradle(\.kts)?$/.test(name);
        if (!isManifest && !SOURCE_EXTENSIONS.test(name)) {
            continue;
        }
        const text = readFileSync(file, 'utf8');
        const report = (path, detail, hit) =>
            violations.push({ file: relative(root, path), detail, category: hit.category, pattern: hit.pattern });
        if (name === 'package.json') {
            checkPackageJson(file, text, blocklist, report);
        } else if (name === 'package-lock.json') {
            checkPackageLock(file, text, blocklist, report);
        } else if (name === 'pom.xml' || isGradle) {
            checkCoordinates(file, text, blocklist, report);
        }
        if (name !== 'package-lock.json') {
            checkSource(file, text, blocklist, report);
        }
    }
    return violations;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    const root = resolve(process.argv[2] ?? join(HERE, '..', '..'));
    // The check's own folder names every blocked SDK and host, so it is not scanned.
    const violations = scan(root, loadBlocklist(), { exclude: [HERE] });
    if (violations.length > 0) {
        console.error('Blocked ad, tracking or marketing SDKs found (docs/privacy/no-ads-no-trackers.md):');
        for (const violation of violations) {
            console.error(`  ${violation.file}: ${violation.detail} [${violation.category}; rule ${violation.pattern}]`);
        }
        process.exit(1);
    }
    console.log('No ad, tracking or marketing SDKs found.');
}
