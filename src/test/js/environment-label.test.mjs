import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { runInNewContext } from "node:vm";

const script = new URL("../../main/resources/static/js/environment-label.js", import.meta.url);
const source = readFileSync(script, "utf8");

function loadCounter(initialValue) {
    let input;
    const label = {
        value: initialValue,
        addEventListener(event, handler) {
            assert.equal(event, "input");
            input = handler;
        }
    };
    const count = { hidden: true, textContent: "", dataset: { limit: "120" } };
    const elements = { label, "label-count": count };
    runInNewContext(source, { document: { getElementById: (id) => elements[id] } });
    return {
        count,
        edit(value) {
            label.value = value;
            input();
        }
    };
}

test("counts code points without surrounding whitespace at the server limit", () => {
    const { count, edit } = loadCounter("");
    assert.equal(count.hidden, false);
    assert.equal(count.textContent, "120 characters remaining.");
    const limit = "x".repeat(119) + "🌱";
    edit(` ${limit} `);
    assert.equal(count.textContent, "0 characters remaining.");
    edit(` ${limit}a `);
    assert.equal(count.textContent, "Remove 1 character.");
    edit(` ${limit}ab `);
    assert.equal(count.textContent, "Remove 2 characters.");
    edit(` ${limit} `);
    assert.equal(count.textContent, "0 characters remaining.");
    edit("x".repeat(119));
    assert.equal(count.textContent, "1 character remaining.");
});

test("strips the same surrounding whitespace as the server", () => {
    const { count, edit } = loadCounter("\u2003" + "x".repeat(120) + "\u3000");
    assert.equal(count.textContent, "0 characters remaining.");
    edit("\u00a0" + "x".repeat(120) + "\u00a0");
    assert.equal(count.textContent, "Remove 2 characters.");
});

test("counts a prefilled label on the initial render", () => {
    assert.equal(loadCounter("Staging").count.textContent, "113 characters remaining.");
    assert.equal(loadCounter("🌱".repeat(122)).count.textContent, "Remove 2 characters.");
});

test("leaves pages without a label form alone", () => {
    assert.doesNotThrow(() => runInNewContext(source, {
        document: { getElementById: () => null }
    }));
});
