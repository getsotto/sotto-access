(() => {
    const label = document.getElementById("label");
    const count = document.getElementById("label-count");
    if (!label || !count) return;

    // The server counts code points after Java's String.strip(), which keeps the non-breaking spaces trim() removes.
    const surroundingWhitespace = /^[\t-\r\x1c- \u1680\u2000-\u2006\u2008-\u200a\u2028\u2029\u205f\u3000]+|[\t-\r\x1c- \u1680\u2000-\u2006\u2008-\u200a\u2028\u2029\u205f\u3000]+$/g;
    const limit = Number(count.dataset.limit);
    const update = () => {
        const remaining = limit - Array.from(label.value.replace(surroundingWhitespace, "")).length;
        if (remaining < 0) {
            const excess = -remaining;
            count.textContent = `Remove ${excess} ${excess === 1 ? "character" : "characters"}.`;
        } else {
            count.textContent = `${remaining} ${remaining === 1 ? "character" : "characters"} remaining.`;
        }
    };

    count.hidden = false;
    label.addEventListener("input", update);
    update();
})();
