import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { runInNewContext } from "node:vm";

const script = new URL("../../main/resources/static/js/request-link.js", import.meta.url);
const source = readFileSync(script, "utf8");
const copied = "Request link copied.";
const manualCopy = "Copy the address from your browser to share the request.";
const location = new URL("https://access.example.test/requests/example");

function loadCopyButton(writeText, { buttonId = "copy-request", pageLocation = location, copyPath } = {}) {
    let click;
    const status = { textContent: "" };
    const elements = {
        [buttonId]: {
            hidden: true,
            dataset: { copyPath },
            addEventListener(event, handler) {
                assert.equal(event, "click");
                click = handler;
            }
        },
        "copy-result": status
    };
    runInNewContext(source, {
        document: { getElementById: (id) => elements[id] },
        navigator: writeText === undefined ? {} : { clipboard: { writeText } },
        window: { location: pageLocation }
    }, { filename: script.pathname });
    return { click, status, button: elements[buttonId] };
}

for (const [outcome, settleLatest, settleEarlier, expected] of [
    ["success", "resolve", "reject", copied],
    ["failure", "reject", "resolve", manualCopy]
]) {
    test(`an earlier copy cannot overwrite the latest ${outcome}`, async () => {
        const earlier = Promise.withResolvers();
        const latest = Promise.withResolvers();
        const pending = [earlier.promise, latest.promise];
        const { click, status } = loadCopyButton(() => pending.shift());
        const earlierClick = click();
        const latestClick = click();

        latest[settleLatest]();
        await latestClick;
        assert.equal(status.textContent, expected);

        earlier[settleEarlier]();
        await earlierClick;
        assert.equal(status.textContent, expected);
    });
}

test("a failed copy gives manual instructions and a retry can succeed", async () => {
    const first = Promise.withResolvers();
    const retry = Promise.withResolvers();
    const pending = [first.promise, retry.promise];
    const written = [];
    const { click, status } = loadCopyButton((url) => {
        written.push(url);
        return pending.shift();
    });

    const firstClick = click();
    first.reject(new Error("Clipboard unavailable"));
    await firstClick;
    assert.equal(status.textContent, manualCopy);

    const retryClick = click();
    retry.resolve();
    await retryClick;
    assert.equal(status.textContent, copied);
    assert.deepEqual(written, [location.href, location.href]);
});

const environmentPath = "/orgs/test-org/environments/env";
const environmentLocation = new URL(`https://access.example.test${environmentPath}?preview=1#reason`);
const environmentOptions = {
    buttonId: "copy-environment",
    pageLocation: environmentLocation,
    copyPath: environmentPath
};
const environmentCopied = "Environment link copied.";
const environmentManualCopy = "Open the published environment link and copy its address from your browser.";

test("environment copy excludes the query and fragment and waits for the clipboard", async () => {
    const pending = Promise.withResolvers();
    const written = [];
    const { click, status, button } = loadCopyButton((url) => {
        written.push(url);
        return pending.promise;
    }, environmentOptions);

    assert.equal(button.hidden, false);
    const copying = click();
    assert.deepEqual(written, [environmentLocation.origin + environmentPath]);
    assert.equal(status.textContent, "");
    pending.resolve();
    await copying;
    assert.equal(status.textContent, environmentCopied);
});

test("environment copy uses the published path after a rejected request submission", async () => {
    const written = [];
    const { click, status } = loadCopyButton(async (url) => { written.push(url); }, {
        ...environmentOptions,
        pageLocation: new URL(`https://access.example.test${environmentPath}/requests`)
    });

    await click();
    assert.deepEqual(written, [environmentLocation.origin + environmentPath]);
    assert.equal(status.textContent, environmentCopied);
});

test("environment copy gives manual instructions when clipboard access fails", async () => {
    const { click, status } = loadCopyButton(async () => {
        throw new Error("Clipboard unavailable");
    }, environmentOptions);
    await click();
    assert.equal(status.textContent, environmentManualCopy);
});

test("environment copy gives manual instructions when the clipboard API is absent", async () => {
    const { click, status } = loadCopyButton(undefined, environmentOptions);
    await click();
    assert.equal(status.textContent, environmentManualCopy);
});

for (const [outcome, settleLatest, settleEarlier, expected] of [
    ["success", "resolve", "reject", environmentCopied],
    ["failure", "reject", "resolve", environmentManualCopy]
]) {
    test(`an earlier environment copy cannot overwrite the latest ${outcome}`, async () => {
        const earlier = Promise.withResolvers();
        const latest = Promise.withResolvers();
        const pending = [earlier.promise, latest.promise];
        const { click, status } = loadCopyButton(() => pending.shift(), environmentOptions);
        const earlierClick = click();
        const latestClick = click();

        latest[settleLatest]();
        await latestClick;
        assert.equal(status.textContent, expected);

        earlier[settleEarlier]();
        await earlierClick;
        assert.equal(status.textContent, expected);
    });
}

test("an environment copy can succeed after a failed attempt", async () => {
    const written = [];
    const { click, status } = loadCopyButton(async (url) => {
        written.push(url);
        if (written.length === 1) throw new Error("Clipboard unavailable");
    }, environmentOptions);

    await click();
    assert.equal(status.textContent, environmentManualCopy);
    await click();
    assert.equal(status.textContent, environmentCopied);
    assert.deepEqual(written, [environmentLocation.origin + environmentPath, environmentLocation.origin + environmentPath]);
});

test("request history copy still excludes query strings and fragments", async () => {
    const written = [];
    const { click, status } = loadCopyButton(async (url) => { written.push(url); }, {
        pageLocation: new URL(`${location.href}?preview=1#history`)
    });
    await click();
    assert.deepEqual(written, [location.href]);
    assert.equal(status.textContent, copied);
});
