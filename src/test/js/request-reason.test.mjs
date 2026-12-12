import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { runInNewContext } from "node:vm";

const script = new URL("../../main/resources/static/js/request-reason.js", import.meta.url);
const source = readFileSync(script, "utf8");

function loadCounter(initialValue) {
    let input;
    const reason = {
        value: initialValue,
        addEventListener(event, handler) {
            assert.equal(event, "input");
            input = handler;
        }
    };
    const count = { hidden: true, textContent: "", dataset: { limit: "500" } };
    const elements = { reason, "reason-count": count };
    runInNewContext(source, { document: { getElementById: (id) => elements[id] } });
    return {
        count,
        edit(value) {
            reason.value = value;
            input();
        }
    };
}

test("counts code points and normalised line breaks at the server limit", () => {
    const { count, edit } = loadCounter("");
    assert.equal(count.hidden, false);
    assert.equal(count.textContent, "500 characters remaining.");
    const line = "x".repeat(498);
    edit(line + "\n");
    assert.equal(count.textContent, "1 character remaining.");
    const limit = line + "\r\n🌱";
    edit(limit);
    assert.equal(count.textContent, "0 characters remaining.");
    edit(limit + "a");
    assert.equal(count.textContent, "Remove 1 character.");
    edit(limit + "ab");
    assert.equal(count.textContent, "Remove 2 characters.");
    edit(limit);
    assert.equal(count.textContent, "0 characters remaining.");
});

test("counts an overlong reason on the initial render", () => {
    const { count } = loadCounter("🌱".repeat(501));
    assert.equal(count.textContent, "Remove 1 character.");
});

test("leaves pages without a request form alone", () => {
    assert.doesNotThrow(() => runInNewContext(source, {
        document: { getElementById: () => null }
    }));
});
