const requestButton = document.getElementById("copy-request");
const copyButton = requestButton ?? document.getElementById("copy-environment");
const copiedMessage = requestButton ? "Request link copied." : "Environment link copied.";
const manualCopyMessage = requestButton
    ? "Copy the address from your browser to share the request."
    : "Open the published environment link and copy its address from your browser.";
let latestCopyAttempt = 0;
copyButton.hidden = false;
copyButton.addEventListener("click", async () => {
    const attempt = ++latestCopyAttempt;
    const status = document.getElementById("copy-result");
    let message = copiedMessage;
    try {
        const path = requestButton ? window.location.pathname : copyButton.dataset.copyPath;
        await navigator.clipboard.writeText(window.location.origin + path);
    } catch {
        message = manualCopyMessage;
    }
    if (attempt === latestCopyAttempt) {
        status.textContent = message;
    }
});
