(() => {
    const label = document.getElementById("label");
    const count = document.getElementById("label-count");
    if (!label || !count) return;

    // The server counts code points after Java's String.strip(), which keeps the non-breaking spaces trim() removes.
    const whitespace = /[\t-\r\x1c- \u1680\u2000-\u2006\u2008-\u200a\u2028\u2029\u205f\u3000]/;
    const strippedLength = (value) => {
        const characters = Array.from(value);
        let start = 0;
        let end = characters.length;
        while (start < end && whitespace.test(characters[start])) start++;
        while (end > start && whitespace.test(characters[end - 1])) end--;
        return end - start;
    };
    const limit = Number(count.dataset.limit);
    const update = () => {
        const remaining = limit - strippedLength(label.value);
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
