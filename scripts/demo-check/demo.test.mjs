// SOC-9: the root demo page labels simulated flows and stores no personal data.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';

const REPOSITORY = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const read = path => readFileSync(join(REPOSITORY, path), 'utf8');
const LABEL = 'Demo · simulated';

/** Runs app.js against a minimal page, recording storage writes and network calls. */
function loadDemo() {
    const elements = new Map();
    const element = id => {
        if (!elements.has(id)) {
            const listeners = {};
            elements.set(id, {
                id, value: '', textContent: '', innerHTML: '', hidden: false, style: {}, children: [],
                classList: { toggle() {}, add() {}, remove() {} },
                setAttribute() {}, focus() {}, reset() {},
                appendChild(child) { this.children.push(child); },
                addEventListener(type, listener) { listeners[type] = listener; },
                dispatch(type) { listeners[type]({ preventDefault() {} }); },
            });
        }
        return elements.get(id);
    };
    const storage = { writes: [], removed: [] };
    const network = [];
    const context = vm.createContext({
        document: {
            getElementById: id => (id === 'toast' && !elements.has('toast') ? null : element(id)),
            createElement: () => ({ style: {}, children: [], appendChild(child) { this.children.push(child); } }),
            createTextNode: text => ({ text }),
            body: { appendChild(node) { elements.set(node.id, Object.assign(element(node.id), node)); } },
        },
        window: { scrollTo() {} },
        localStorage: {
            getItem: () => null,
            setItem: (key, value) => storage.writes.push([key, value]),
            removeItem: key => storage.removed.push(key),
        },
        fetch: (...args) => network.push(args),
        requestAnimationFrame() {}, setTimeout() {}, clearTimeout() {},
    });
    vm.runInContext(read('app.js'), context);
    return { context, element, storage, network };
}

function toastText(demo) {
    return demo.element('toast').children.map(child => child.textContent ?? child.text).join(' ');
}

// Acceptance: every simulated flow in the demo is visibly labelled as simulated.
test('every action that pretends to do something shows the simulated label', () => {
    const script = read('app.js');
    const actions = [...script.matchAll(/onclick=\\?"(\w+)\(/g)].map(match => match[1]);
    const navigation = new Set(['go', 'pickVote', 'castVote', 'simulated']);
    assert.deepEqual(actions.filter(action => !navigation.has(action)), []);
    assert.ok(actions.filter(action => action === 'simulated').length >= 5);

    const demo = loadDemo();
    vm.runInContext("simulated('No payment was made.')", demo.context);
    assert.match(toastText(demo), new RegExp(`^${LABEL} No payment was made\\.$`));
});

test('casting a vote reports a simulated outcome, not a success', () => {
    const demo = loadDemo();
    vm.runInContext("pickVote('yes'); castVote();", demo.context);
    assert.ok(toastText(demo).startsWith(LABEL));
    assert.match(toastText(demo), /No vote was cast/);
});

test('the prototype and the booking form carry a visible label on the page', () => {
    const page = read('index.html');
    assert.match(page, /class="sim-banner"[^>]*>Demo · simulated/);
    assert.match(page, /id="df-note">Demo · simulated/);
    assert.match(page, /id="dd-title">Demo · simulated/);
    assert.doesNotMatch(page, /You're on the list|we'll reach out/);
});

// Acceptance: the demo stores no personal data in local storage.
test('submitting the booking form stores and sends nothing', () => {
    const demo = loadDemo();
    demo.element('df-name').value = 'R. Menon';
    demo.element('df-society').value = 'Maple Residency';
    demo.element('df-contact').value = '9876543210';
    demo.element('demo-form').dispatch('submit');

    assert.deepEqual(demo.storage.writes, []);
    assert.deepEqual(demo.network, []);
    assert.equal(demo.element('demo-done').hidden, false);
    assert.match(demo.element('dd-msg').textContent, /Nothing was sent or saved/);
    assert.doesNotMatch(demo.element('dd-msg').textContent, /9876543210|Menon/);
});

test('contacts saved by an earlier version are removed, and nothing writes to browser storage', () => {
    assert.deepEqual(loadDemo().storage.removed, ['societix_leads']);
    for (const file of ['app.js', 'index.html']) {
        assert.doesNotMatch(read(file), /localStorage\.setItem|sessionStorage|indexedDB|document\.cookie/);
    }
});

// Acceptance: the web-app spec states that success is shown only from confirmed server state.
test('the web-app spec carries the confirmed-state rule', () => {
    const spec = read('docs/standards/web-app.md');
    assert.match(spec, /success state is shown only from a server response/i);
    assert.match(spec, /Demo · simulated/);
});
