(() => {
    const label = document.getElementById("label");
    const count = document.getElementById("label-count");
    if (!label || !count) return;

    // The server strips surrounding whitespace and counts code points.
    const limit = Number(count.dataset.limit);
    const update = () => {
        const remaining = limit - Array.from(label.value.trim()).length;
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
