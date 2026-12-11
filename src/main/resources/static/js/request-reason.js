(() => {
    const reason = document.getElementById("reason");
    const count = document.getElementById("reason-count");
    if (!reason || !count) return;

    const limit = Number(count.dataset.limit);
    const update = () => {
        const length = Array.from(reason.value.replace(/\r\n?/g, "\n")).length;
        const remaining = limit - length;
        if (remaining < 0) {
            const excess = -remaining;
            count.textContent = `Remove ${excess} ${excess === 1 ? "character" : "characters"}.`;
        } else {
            count.textContent = `${remaining} ${remaining === 1 ? "character" : "characters"} remaining.`;
        }
    };

    count.hidden = false;
    reason.addEventListener("input", update);
    update();
})();
