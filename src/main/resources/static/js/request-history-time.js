const timeZoneControl = document.getElementById("request-time-zone");
const localTimeToggle = timeZoneControl.querySelector("input");

try {
    const formatOptions = {
        day: "numeric",
        month: "short",
        year: "numeric",
        hour: "2-digit",
        minute: "2-digit",
        hourCycle: "h23",
        timeZoneName: "shortOffset"
    };
    const localTimeFormat = () => new Intl.DateTimeFormat("en-GB", formatOptions);
    const initialFormat = localTimeFormat();
    const timestampElements = Array.from(document.querySelectorAll("main time[datetime]:not([data-exact-time])"))
        .filter((element) => !/^\d{4}-\d{2}-\d{2}$/.test(element.dateTime));
    const displays = timestampElements.map((element) => {
        // Instant can include more fractional digits than the browser Date format.
        const instant = new Date(element.dateTime.replace(/(\.\d{3})\d+Z$/, "$1Z"));
        initialFormat.format(instant);
        return { element, utc: element.textContent, instant };
    });

    const preferenceKey = "sotto.access.requestTimes.local";
    const renderTimes = () => {
        const format = localTimeToggle.checked ? localTimeFormat() : null;
        for (const { element, utc, instant } of displays) {
            element.textContent = format === null ? utc : format.format(instant);
        }
    };
    const restorePreference = () => {
        try {
            localTimeToggle.checked = window.sessionStorage.getItem(preferenceKey) === "true";
        } catch {
            // Keep the current choice if the browser blocks storage.
        }
        renderTimes();
    };

    localTimeToggle.checked = false;
    restorePreference();
    localTimeToggle.addEventListener("change", () => {
        renderTimes();
        try {
            window.sessionStorage.setItem(preferenceKey, String(localTimeToggle.checked));
        } catch {
            // The reader can still switch times on the current page.
        }
    });
    window.addEventListener("pageshow", (event) => {
        if (event.persisted) restorePreference();
    });
    timeZoneControl.hidden = false;
} catch (error) {
    // Keep the UTC display if the browser cannot format an offset or a timestamp.
    if (!(error instanceof RangeError)) throw error;
}
