import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { runInNewContext } from "node:vm";

const script = new URL("../../main/resources/static/js/request-history-time.js", import.meta.url);
const source = readFileSync(script, "utf8");
const submitted = "2026-12-09T00:15:00.123456Z";
const approved = "2026-12-09T00:45:00Z";
const utc = ["9 Dec 2026, 00:15 UTC", "9 Dec 2026, 00:15 UTC", "9 Dec 2026, 00:45 UTC"];
const local = ["8 Dec 2026, 16:15 GMT-8", "8 Dec 2026, 16:15 GMT-8", "8 Dec 2026, 16:45 GMT-8"];
const london = ["9 Dec 2026, 00:15 GMT+0", "9 Dec 2026, 00:15 GMT+0", "9 Dec 2026, 00:45 GMT+0"];
const instants = [submitted, submitted, approved];

function sessionStorage() {
    const values = new Map();
    return {
        getItem: (key) => values.get(key) ?? null,
        setItem: (key, value) => values.set(key, value)
    };
}

function requestTimeView(storage = sessionStorage()) {
    const times = instants.map((dateTime, index) => ({ dateTime, textContent: utc[index] }));
    const digestDay = { dateTime: "2026-12-09", textContent: "9 Dec 2026" };
    const deadline = {
        dateTime: "2026-12-09T01:15:12.123456Z",
        textContent: "2026-12-09T01:15:12.123456Z"
    };
    let timeZone = "America/Los_Angeles";
    let change;
    let pageShow;
    const toggle = {
        checked: true,
        addEventListener(event, handler) {
            assert.equal(event, "change");
            change = handler;
        }
    };
    const control = {
        hidden: true,
        querySelector(selector) {
            assert.equal(selector, "input");
            return toggle;
        }
    };
    runInNewContext(source, {
        document: {
            getElementById(id) {
                assert.equal(id, "request-time-zone");
                return control;
            },
            querySelectorAll(selector) {
                assert.equal(selector, "main time[datetime]:not([data-exact-time])");
                return [...times, digestDay];
            }
        },
        window: {
            get sessionStorage() {
                if (storage === null) throw new DOMException("Storage blocked", "SecurityError");
                return storage;
            },
            addEventListener(event, handler) {
                assert.equal(event, "pageshow");
                pageShow = handler;
            }
        },
        Intl: {
            DateTimeFormat: function (locale, options) {
                assert.equal(options.timeZone, undefined);
                return new Intl.DateTimeFormat(locale, { ...options, timeZone });
            }
        }
    }, { filename: script.pathname });

    return {
        control,
        toggle,
        times,
        digestDay,
        deadline,
        text: () => times.map((time) => time.textContent),
        setTimeZone(value) {
            timeZone = value;
        },
        chooseLocalTime(checked) {
            toggle.checked = checked;
            change();
        },
        restoreFromCache() {
            pageShow({ persisted: true });
        }
    };
}

test("local time can cross midnight and switch back without changing the saved instants or order", () => {
    const view = requestTimeView();
    assert.equal(view.control.hidden, false);
    assert.equal(view.toggle.checked, false);
    assert.deepEqual(view.text(), utc);

    view.chooseLocalTime(true);
    assert.deepEqual(view.text(), local);
    assert.deepEqual(view.times.map((time) => time.dateTime), instants);

    view.chooseLocalTime(false);
    assert.deepEqual(view.text(), utc);
    assert.deepEqual(view.times.map((time) => time.dateTime), instants);
});

test("selecting local time again uses the browser's current time zone", () => {
    const view = requestTimeView();
    view.chooseLocalTime(true);
    assert.deepEqual(view.text(), local);

    view.setTimeZone("Europe/London");
    view.chooseLocalTime(false);
    assert.deepEqual(view.text(), utc);
    view.chooseLocalTime(true);
    assert.deepEqual(view.text(), london);
});

test("the choice follows a tab between views, including a return to a cached page", () => {
    const storage = sessionStorage();
    const queue = requestTimeView(storage);
    queue.chooseLocalTime(true);

    const history = requestTimeView(storage);
    assert.equal(history.toggle.checked, true);
    assert.deepEqual(history.text(), local);
    assert.deepEqual(requestTimeView().text(), utc);

    history.chooseLocalTime(false);
    queue.restoreFromCache();
    assert.equal(queue.toggle.checked, false);
    assert.deepEqual(queue.text(), utc);
    assert.deepEqual(requestTimeView(storage).text(), utc);
});

test("a reader can still switch times on the current page with storage blocked", () => {
    const view = requestTimeView(null);
    assert.deepEqual(view.text(), utc);
    view.chooseLocalTime(true);
    assert.deepEqual(view.text(), local);
    view.restoreFromCache();
    assert.deepEqual(view.text(), local);
    view.chooseLocalTime(false);
    assert.deepEqual(view.text(), utc);
});

test("the UTC digest day stays fixed when notices switch to local time", () => {
    const view = requestTimeView();
    view.chooseLocalTime(true);
    assert.deepEqual(view.text(), local);
    assert.equal(view.digestDay.textContent, "9 Dec 2026");
});

test("exact grant deadlines retain all fractional digits when local time is enabled", () => {
    const view = requestTimeView();
    view.chooseLocalTime(true);
    assert.deepEqual(view.text(), local);
    assert.equal(view.deadline.textContent, "2026-12-09T01:15:12.123456Z");
});
