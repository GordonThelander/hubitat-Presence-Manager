/*
 * Presence Manager
 * Namespace: Hubitat Integrations
 * Version: 5.3.5
 * See git log for the detailed per-version changelog; non-obvious behaviour is
 * documented inline at the relevant code rather than repeated here.
 *
 * Purpose:
 * - Aggregate household presence from named people, Hubitat mobile geolocation presence devices, phone IP checks, Third Party Services switches and Guest Mode.
 * - Use Guest Mode as the single combined guest / visitor override model.
 * - Drive an application main status switch at the top of the app configuration.
 *
 * Decision principle:
 * - Fast to occupied, conservative to empty.
 * - Guest Mode overrides normal absence and holds the house occupied.
 * - Presence wins conflicts.
 */

definition(
    name: "Presence Manager",
    namespace: "Hubitat Integrations",
    author: "Gordon Thelander",
    description: "Household presence manager using Hubitat mobile geolocation, optional IP test checks, Third Party Services switches and Guest Mode.",
    category: "Convenience",
    iconUrl: "https://raw.githubusercontent.com/hubitat/HubitatPublic/master/resources/icons/blank.png",
    iconX2Url: "https://raw.githubusercontent.com/hubitat/HubitatPublic/master/resources/icons/blank.png",
    singleInstance: true,
    installOnOpen: true,
    // Executions are queued one at a time, so plain `state` (loaded once at the start
    // of an execution, written once at its end) is safe and no handler can lose another's
    // update. Before 5.3.0 the app used atomicState everywhere: every touch re-read or
    // re-wrote the whole state map, about 40 round trips per presence event. Presence
    // events are low rate, so queuing them behind each other costs nothing that matters.
    singleThreaded: true
)

preferences {
    page(name: "mainPage", title: "", install: true, uninstall: true)
    page(name: "configPage", title: "Application Child Switch Configuration", install: false, uninstall: false)
    page(name: "peoplePage", title: "User Configuration", install: false, uninstall: false)
    page(name: "activityReportPage", title: "Activity Report", install: false, uninstall: false)
    page(name: "presenceReportPage", title: "Presence Report", install: false, uninstall: false)
    page(name: "advancedConfigPage", title: "Advanced Configuration", install: false, uninstall: false)
}

// Single source of truth for the version shown on Advanced Configuration - keep in
// sync with the header comment above and packageManifest.json's "version" field
// when bumping (same three-way sync this project already requires for those two).
String appVersionText() { return "5.3.5" }

def installed() {
    initialiseState()
    initialize()
}

def updated() {
    unsubscribe()
    unschedule()
    initialiseState()
    initialize()
}

def uninstalled() {
    unsubscribe()
    unschedule()
}

def appButtonHandler(String btn) {
    if (btn == "createChildBtn") {
        createOrUpdateOutputChild()
        if (masterPresenceStatusConfigured()) {
            state.masterSetupMessage = "Application switch configuration has been updated."
            addHistory("configuration", "Application switch configuration created / updated")
            schedulePostMasterSetup()
        }
        return
    }

    if (!masterPresenceStatusConfigured()) {
        state.lastDecision = "Blocked - configure the application main status switch first"
        addHistory("blocked", state.lastDecision)
        logWarn(state.lastDecision)
        return
    }

    if (btn == "createGuestModeSwitchBtn") {
        schedulePostMasterSetup()
    }

    if (btn?.startsWith("savePersonBtn")) {
        Integer saveIndex = personSaveIndexFromButton(btn)
        if (saveIndex) {
            savePerson(saveIndex)
            unsubscribe()
            unschedule()
            initialize(true)
            schedulePersonIpTest(saveIndex)
            runIn(2, "refreshEvidenceSubscriptions", [overwrite: true])
        }
    }

    if (btn == "createPersonBtn") {
        Integer saveIndex = currentDraftPersonIndex()
        if (saveIndex) {
            savePerson(saveIndex)
            unsubscribe()
            unschedule()
            initialize(true)
            schedulePersonIpTest(saveIndex)
            runIn(2, "refreshEvidenceSubscriptions", [overwrite: true])
        }
    }

    if (btn == "addPersonBtn") {
        addAnotherPerson()
        unsubscribe()
        unschedule()
        initialize(true)
    }

    if (btn?.startsWith("editPersonBtn")) {
        Integer editIndex = personEditIndexFromButton(btn)
        if (editIndex) {
            editPerson(editIndex)
        }
    }

    if (btn?.startsWith("cancelEditPersonBtn")) {
        Integer cancelIndex = personCancelEditIndexFromButton(btn)
        if (cancelIndex) {
            cancelEditPerson(cancelIndex)
        }
    }
    if (btn == "pingNowBtn") runPingChecks()
    if (btn == "lookupAddressBtn") lookupApproximateAddress()

    if (btn == "refreshDataBtn") {
        // Manual Refresh data intentionally uses one completed IP sweep as the
        // immediate decision input. Scheduled checks continue to use the normal
        // IP failure threshold and are not changed by this path.
        runManualDashboardRefresh()
    }

    if (btn == "evaluateNowBtn") {
        if (allConfiguredIps()) runPingChecks()
        else evaluateOccupancy("manual evaluation")
    }

    if (btn?.startsWith("deletePersonBtn")) {
        Integer deleteIndex = personIndexFromButton(btn)
        if (deleteIndex) {
            deletePerson(deleteIndex)
            unsubscribe()
            unschedule()
            initialize(true)
        }
    }

    if (btn == "startGuestModeBtn") startGuestMode()
    if (btn == "cancelGuestModeBtn") cancelGuestMode()
    if (btn == "clearHistoryBtn") clearHistory()
    if (btn == "testNotificationBtn") sendTestNotification()
    if (btn == "forceHomeBtn") forceOverrideHome()
    if (btn == "forceAwayBtn") forceOverrideAway()
    if (btn == "removeForceBtn") removeForceOverride()
}

def mainPage(params = null) {
    initialiseState()
    return dynamicPage(name: "mainPage", title: "", install: true, uninstall: true) {
        if (!masterPresenceStatusConfigured()) {
            section("<b>Application Child Switch Configuration</b>") {
                paragraph "<span style='color:red;'>Please choose the name of your main presence switch* before configuring individual users, etc.</span>"
                outputSwitchAssignmentInputs()
                if (masterPresenceStatusConfigured()) outputSwitchReadyStatusHtml(false)
            }
        } else {
            section("") {
                paragraph statusHtml()
            }

            section("<b>Controls</b>") {
                // Keep the refresh control and its helper text as full-width rows.
                // Explicit 1/11 Hubitat grid widths collapse the Refresh data button
                // and wrap the helper text on phone-width screens.
                input "refreshDataBtn", "button", title: "Refresh data", submitOnChange: true
                paragraph "<span style='color:#777;'>Schedule running in the background, this a manual refresh</span>"
                input "forceHomeBtn", "button", title: "Force Home", submitOnChange: true
                input "forceAwayBtn", "button", title: "Force Away", submitOnChange: true
                input "removeForceBtn", "button", title: "Remove Force", submitOnChange: true

                input "guestModeDurationHours", "number",
                    title: "Guest mode timer (hours)",
                    description: "Whole hours only. Minimum 1.",
                    defaultValue: 4,
                    required: true,
                    range: "1..168",
                    submitOnChange: true

                if (guestModeDurationHoursIsValid()) {
                    input "startGuestModeBtn", "button", title: "Guest Mode On", submitOnChange: true
                } else {
                    paragraph "<span style='color:red;font-weight:bold;'>Guest Mode requires a whole number of hours, minimum 1.</span>"
                }
                input "cancelGuestModeBtn", "button", title: "Guest Mode Off", submitOnChange: true

                paragraph guestModeMainTimerHtml()
            }

            section("<b>Notification Configuration</b>") {
                input "notificationDevices", "capability.notification",
                    title: "Notification devices",
                    description: "Select devices.",
                    multiple: true,
                    required: false,
                    submitOnChange: true
                input "testNotificationBtn", "button", title: "Test Notification", submitOnChange: true
            }

            section("<b>Navigation</b>") {
                href(name: "peopleConfigLink", title: "Manage Users", description: "Add, edit or delete users.", page: "peoplePage")
                href(name: "activityReportLink", title: "Activity Report", description: "Last ${historyLimitValue()} report events.", page: "activityReportPage")
                href(name: "presenceReportLink", title: "Presence Report", description: "Daily hours home, last ${presenceReportDayCount()} days.", page: "presenceReportPage")
                href(name: "advancedConfigLink", title: "Advanced Configuration", description: "Third Party Services, weighting, IP and diagnostics.", page: "advancedConfigPage")
            }
        }
    }
}

// Shared main-status-switch assignment inputs used by mainPage's initial setup gate,
// configPage and advancedConfigPage, so the three pages cannot drift out of sync again.
void outputSwitchAssignmentInputs() {
    input "outputMode", "enum",
        title: "Main status switch assignment",
        options: [
            "child":"Create / use the application main child switch",
            "existing":"Assign main status to an existing switch",
            "presence":"Assign main status to an existing writable presence / aggregator device"
        ],
        defaultValue: "child",
        required: true,
        submitOnChange: true

    String selectedOutputMode = (outputMode ?: "child").toString()
    if (selectedOutputMode == "existing") {
        input "outputSwitch", "capability.switch",
            title: "Existing switch to use as the main status target",
            description: "on = Home, off = Away. Use this when you want Presence Manager to drive an existing virtual switch.",
            multiple: false,
            required: true,
            submitOnChange: true
    } else if (selectedOutputMode == "presence") {
        input "outputPresenceDevice", "capability.presenceSensor",
            title: "Existing writable presence / aggregation device to use as the main status target",
            description: "The target must expose writable commands such as on/off, markPresent/markAway, arrived/departed or present/notPresent. A read-only presence sensor cannot be driven.",
            multiple: false,
            required: true,
            submitOnChange: true
    } else {
        input "childDeviceName", "text",
            title: "<b>Application main child switch name</b>",
            defaultValue: "Presence Manager Main Status",
            required: true,
            submitOnChange: true
    }

    paragraph "<b>Application Guest Mode child switch name</b><br/>${html(configuredGuestModeChildName())}"
    input "createChildBtn", "button", title: "Save / update application switch configuration", submitOnChange: true
}

// Shared "ready" confirmation shown once the main status switch is configured.
// masterPresenceStatusConfigured() is true for all three assignment modes (child,
// existing, presence), so this must not be gated on outputMode == "child" the way
// configPage used to be - that hid the ready message for the other two modes.
void outputSwitchReadyStatusHtml(Boolean includeGuestSwitchStatus) {
    paragraph "<span style='color:green;font-weight:bold;'>Application main status switch is ready.</span>"
    if (includeGuestSwitchStatus) paragraph guestSwitchCreatedHtml()
}

String responsiveUiCssHtml() {
    return """
<style>
/* Presence Manager responsive UI - keeps desktop tables and switches phones to stacked cards. */
.pm-desktop { display:block; min-width:0; }
.pm-mobile { display:none; min-width:0; }
/* min-width:0 matters here: if Hubitat's own page layout puts this content inside
   a flex or grid container anywhere up the ancestor chain, a flex/grid item's
   default min-width is auto (not 0), which stops it from ever shrinking below the
   width its content wants - so a wide table inside would just keep growing the
   ancestor (forcing the whole page to scroll, or clipping) instead of overflowing
   *this* div the way overflow-x:auto here is meant to. min-width:0 removes that
   floor so this div, not some ancestor, is what actually becomes scrollable. */
.pm-table-wrap { display:block; width:100%; max-width:100%; min-width:0; overflow-x:auto; -webkit-overflow-scrolling:touch; }
/* Standing convention: every table in this app auto-widths its columns to content
   (pm-scroll-table for multi-column data, pm-kv-table for label:value pairs), wrapped
   in pm-table-wrap so a table wider than the screen scrolls horizontally instead of
   forcing fixed/percentage column widths that leave uneven gaps or squeeze content.
   There used to be a fixed-width .pm-table class here - retired in favour of this. */
/* Grid rather than a fixed min-width label column, so the label column auto-sizes
   to whichever row's label is widest and every row's value starts at the same X
   position, instead of guessing a pixel width that may not fit future labels. */
.pm-overall { display:grid; grid-template-columns:max-content 1fr; column-gap:24px; row-gap:4px; align-items:center; padding:4px 0; }
.pm-overall-label { font-weight:bold; }
/* Cards paint their own white background, so they must set their own text colour too.
   Without it the text inherits the page colour, which is near-white in Hubitat's dark
   theme, so names and IP addresses were white on white on phones. */
.pm-card { border:1px solid #ddd; border-radius:8px; padding:10px; margin:10px 0; background:#fff; color:#222; box-sizing:border-box; max-width:100%; overflow:hidden; }
.pm-card-title { font-weight:bold; font-size:16px; margin-bottom:8px; }
.pm-field { margin-top:8px; }
.pm-label { font-weight:bold; color:#444; font-size:12px; line-height:1.25; }
.pm-value { margin-top:2px; line-height:1.35; overflow-wrap:anywhere; word-break:break-word; white-space:normal; }
.pm-muted { color:#777; }
.pm-event-card { border:1px solid #ddd; border-radius:8px; padding:10px; margin:10px 0; background:#fff; color:#222; box-sizing:border-box; }
.pm-event-time { font-weight:bold; margin-bottom:6px; }
.pm-event-type { color:#444; font-weight:bold; margin-bottom:4px; }

/* General-purpose auto-width data table (multiple columns, header row). No
   table-layout:fixed, so column PROPORTIONS are still driven by content, not
   forced equal or to arbitrary percentages - but width:100% means the table
   itself always fills its container like every other table on the page instead
   of shrinking to a half-empty-looking box when there isn't much content, with
   any leftover space distributed across columns by the browser rather than
   forced onto one. Pair with pm-table-wrap so it scrolls horizontally on narrow
   screens if content genuinely doesn't fit, instead of squeezing unreadably thin. */
.pm-scroll-table { border-collapse:collapse; width:100%; }
.pm-scroll-table th, .pm-scroll-table td { border:1px solid #ddd; padding:4px calc(10px + 1ch); text-align:left; white-space:nowrap; }
.pm-scroll-table th.pm-date-col, .pm-scroll-table td.pm-date-col { min-width:150px; }
.pm-scroll-table th.pm-hours-col, .pm-scroll-table td.pm-hours-col { min-width:90px; text-align:right; }
.pm-scroll-table tr.pm-total-row td { border-top:2px solid #444; font-weight:bold; }

/* Same auto-width behaviour as pm-scroll-table, but for tables that can hold long
   freeform text (Activity Report detail messages, evidence lists) where forcing
   nowrap would make the table absurdly wide instead of just wrapping the text.
   overflow-wrap:break-word only breaks a word if there's truly no other way to
   avoid overflow, and doesn't change how the browser computes the column's
   minimum content width - overflow-wrap:anywhere (removed here) does change that
   calculation, which is what let table auto-layout shrink a column down to almost
   nothing and wrap ordinary short words letter by letter on narrow screens. */
.pm-scroll-table-wrap { border-collapse:collapse; width:100%; }
.pm-scroll-table-wrap th, .pm-scroll-table-wrap td { border:1px solid #ddd; padding:4px calc(10px + 1ch); text-align:left; vertical-align:top; white-space:normal; overflow-wrap:break-word; }

/* General-purpose auto-width label:value table (rowHtml/rowHtmlRawValue). The label
   column sizes to its own longest label per table - it can't line up pixel-for-pixel
   with a different table's label column since they're separate <table> elements, but
   within a table it's exact instead of a guessed pixel width. */
.pm-kv-table { border-collapse:collapse; width:100%; }
.pm-kv-table td { border:1px solid #ddd; padding:4px calc(4px + 1ch); vertical-align:top; overflow-wrap:break-word; }
.pm-kv-table td.pm-kv-label { font-weight:bold; white-space:nowrap; }

/* Keep only real action buttons normalised. Do not touch Hubitat card/page layout classes. */
input[type='submit'],
button,
.btn {
    min-width:132px !important;
    width:132px !important;
    box-sizing:border-box !important;
    text-align:center !important;
}

@media only screen and (max-width: 640px) {
    .pm-desktop { display:none !important; }
    .pm-mobile { display:block !important; }
    .pm-overall { display:block; }
    .pm-overall-label { margin-bottom:6px; }
    input[type='submit'], button, .btn {
        min-width:0 !important;
        max-width:100% !important;
        width:100% !important;
        margin-top:6px !important;
    }
}
</style>
"""
}

def configPage(params = null) {
    initialiseState()
    return dynamicPage(name: "configPage", title: "Application Child Switch Configuration", install: false, uninstall: false) {
        section("<b>Navigation</b>") {
            href(name: "mainPageLink", title: "Back to status dashboard", description: "Return to the operational dashboard.", page: "mainPage")
            href(name: "advancedPageLink", title: "Advanced Configuration", description: "Open the full configuration screen.", page: "advancedConfigPage")
        }

        section("<b>Application Child Switch Configuration</b>") {
            paragraph "This page controls the two app-level switches: the main household status target and the Guest Mode child switch."
            paragraph applicationChildSwitchSummaryHtml()

            outputSwitchAssignmentInputs()

            if (masterPresenceStatusConfigured()) {
                outputSwitchReadyStatusHtml(true)
            } else {
                paragraph "<span style='color:red;font-weight:bold;'>Configure the application main status switch before configuring users, services, Guest Mode or advanced behaviour.</span>"
            }
        }
    }
}

def activityReportPage(params = null) {
    initialiseState()
    return dynamicPage(name: "activityReportPage", title: "Activity Report", install: false, uninstall: false) {
        section("<b>Navigation</b>") {
            href(name: "mainPageLinkFromActivity", title: "Back to status dashboard", description: "Return to the operational dashboard.", page: "mainPage")
        }

        section("<b>Activity Report Controls</b>") {
            input "clearHistoryBtn", "button", title: "Clear Activity Report", submitOnChange: true
        }

        section("<b>Last ${historyLimitValue()} report events</b>") {
            paragraph activityReportHtml()
        }
    }
}

def presenceReportPage(params = null) {
    initialiseState()
    return dynamicPage(name: "presenceReportPage", title: "Presence Report", install: false, uninstall: false) {
        section("<b>Navigation</b>") {
            href(name: "mainPageLinkFromPresenceReport", title: "Back to status dashboard", description: "Return to the operational dashboard.", page: "mainPage")
        }

        section("<b>Rolling ${presenceReportDayCount()} day presence report</b>") {
            paragraph "Time present per user device per day, rounded to the nearest 15 minutes."
            paragraph presenceReportHtml()
        }
    }
}

def advancedConfigPage(params = null) {
    initialiseState()
    return dynamicPage(name: "advancedConfigPage", title: "Advanced Configuration", install: false, uninstall: false) {
        section {
            paragraph "<span style='color:#1a73e8;'>Version ${appVersionText()}</span>"
        }

        section("<b>Navigation</b>") {
            href(name: "mainPageLinkFromAdvanced", title: "Back to status dashboard", description: "Return to the operational dashboard.", page: "mainPage")
            href(name: "peoplePageLinkFromAdvanced", title: "Manage Users", description: "Open User Configuration.", page: "peoplePage")
            href(name: "activityPageLinkFromAdvanced", title: "Activity Report", description: "Last ${historyLimitValue()} report events.", page: "activityReportPage")
        }

        section("<b>Application Child Switch Configuration</b>") {
            paragraph "This page controls the two app-level switches: the main household status target and the Guest Mode child switch. Keep it available here for recovery if either switch is renamed, replaced or deleted."
            paragraph applicationChildSwitchSummaryHtml()

            outputSwitchAssignmentInputs()

            if (masterPresenceStatusConfigured()) {
                outputSwitchReadyStatusHtml(true)
                input "evaluateNowBtn", "button", title: "Evaluate now", submitOnChange: true
            } else {
                paragraph "<span style='color:red;font-weight:bold;'>Configure the application main status switch before configuring advanced behaviour.</span>"
            }
        }

        if (masterPresenceStatusConfigured()) {
            section("<b>Third Party Services config</b>") {
                // Guidance text lives entirely in this paragraph, before the input, rather
                // than in the input's own description: field. That field renders as part of
                // the same native widget as the device-picker button below it, and on some
                // screens the two visually collided - Hubitat owns that internal layout, not
                // this app, so there's no reliable way to insert spacing inside the widget
                // itself. Putting the text in its own paragraph before the button guarantees
                // no overlap, since they're then two separate elements in normal page flow.
                paragraph "Optional whole-house or system-level presence evidence from Google Home, Alexa, SmartThings or similar services mirrored into Hubitat. on = home evidence, off = departed/away evidence. Use this for platform-level services, not per-person evidence."
                input "houseEvidenceSwitches", "capability.switch",
                    title: "Third Party Services switches",
                    multiple: true,
                    required: false,
                    submitOnChange: true

            }

            section("<b>Weighting and stale evidence</b>") {
                paragraph "Default weighting favours local evidence without making one third-party service authoritative. IP is strong because it proves the phone is on the LAN, but it is still imperfect because a phone can be left at home."
                input "arrivalDelaySeconds", "number",
                    title: "Arrival delay in seconds",
                    defaultValue: 0,
                    required: false,
                    submitOnChange: true

                input "departureDelayMinutes", "number",
                    title: "Departure delay in minutes",
                    description: "Recommended: 5-15",
                    defaultValue: 10,
                    required: false,
                    submitOnChange: true

                input "personPresentThreshold", "number",
                    title: "Person present score threshold",
                    description: "Recommended: 60",
                    defaultValue: 60,
                    required: true,
                    submitOnChange: true

                input "housePresentThreshold", "number",
                    title: "Third Party Services score threshold",
                    description: "Recommended: 60",
                    defaultValue: 60,
                    required: true,
                    submitOnChange: true

                input "ipWeight", "number",
                    title: "IP reachable weight",
                    description: "Recommended: 100",
                    defaultValue: 100,
                    required: true,
                    submitOnChange: true

                input "mobilePresenceWeight", "number",
                    title: "Hubitat mobile geolocation presence weight",
                    description: "Recommended: 100",
                    defaultValue: 100,
                    required: true,
                    submitOnChange: true

                input "houseSwitchWeight", "number",
                    title: "Third Party Services switch weight",
                    description: "Recommended: 60 for Google Home, Alexa or SmartThings services",
                    defaultValue: 60,
                    required: true,
                    submitOnChange: true

                input "staleEvidenceHours", "number",
                    title: "Ignore non-IP evidence after this many hours without an event",
                    description: "Recommended: 48 hours. Hubitat mobile presence only reports on arrive/depart transitions, not on a repeating schedule, so someone who simply stays home for a normal weekend can go well past 12-24 hours with no new event even though the reading is still accurate - a short threshold here flags that as stale for no real reason. This setting is really a dead-sensor timeout, not a freshness check, so it should stay well above your household's longest normal at-home stretch.",
                    defaultValue: 48,
                    required: true,
                    submitOnChange: true
            }

            section("<b>IP configuration</b>") {
                input "requireLocalIpSubnet", "bool",
                    title: "Require IP addresses to be on the same local /24 network as this Hubitat hub",
                    description: "Recommended on. Turn off only for routed VLAN/subnet designs Hubitat can reach.",
                    defaultValue: true,
                    required: false,
                    submitOnChange: true

                input "pingIntervalSeconds", "enum",
                    title: "IP check interval",
                    description: "Recommended: 5 minutes for phones. A shorter interval means more frequent evaluation cycles for the whole app (evidence re-checks, history writes), not just more pings - 5 minutes keeps that overhead modest without meaningfully slowing down departure detection.",
                    options: ["30":"30 seconds", "60":"1 minute", "120":"2 minutes", "300":"5 minutes", "600":"10 minutes"],
                    defaultValue: "300",
                    required: true,
                    submitOnChange: true

                input "pingCount", "enum",
                    title: "Ping count per check",
                    options: ["1":"1 ping", "2":"2 pings", "3":"3 pings", "4":"4 pings"],
                    defaultValue: "3",
                    required: true,
                    submitOnChange: true

                input "ipFailureThreshold", "number",
                    title: "Consecutive failed IP checks before an IP counts as away",
                    description: "Recommended: 1 when using 5-minute checks - at that interval, waiting for multiple consecutive failures adds real delay to detecting a genuine departure, since each check is already spaced 5 minutes apart. Raise this only if you're using a shorter interval and want more confirmation before counting an IP as away.",
                    defaultValue: 1,
                    required: true,
                    submitOnChange: true

                input "pingNowBtn", "button", title: "Ping now", submitOnChange: true
            }

            section("<b>Arrival hints (optional)</b>") {
                // Same reason as Third Party Services above: the guidance sits in its own paragraph before the picker.
                paragraph "Opening one of these doors makes Presence Manager check the phones of anyone who is away on the network straight away, and again every 30 seconds for about 2 minutes while they are still away, instead of waiting for the next IP check. A door never marks anyone present by itself: only a phone that answers does, so a door opened on the way out changes nothing. Needs IP addresses set for the people. A new hint starts at most once a minute."
                input "arrivalHintContacts", "capability.contactSensor",
                    title: "Doors that hint someone may be arriving (check now)",
                    multiple: true,
                    required: false,
                    submitOnChange: true
            }

            section("<b>Approximate address (optional)</b>") {
                paragraph "Reverse-geocodes the hub's configured home coordinates via OpenStreetMap's free Nominatim service and shows a street-level approximation near Overall Status on the main page. Sends those coordinates to OpenStreetMap each time you look it up. Off by default, and never looked up automatically - use the button below."
                input "showApproximateAddress", "bool",
                    title: "Show approximate address on the main page",
                    defaultValue: false,
                    required: false,
                    submitOnChange: true
                input "lookupAddressBtn", "button", title: "Look up address now", submitOnChange: true
                paragraph approximateAddressStatusHtml()
            }

            section("<b>Diagnostic Mode</b>") {
                paragraph decisionDetailHtml()

                input "historyLimit", "number",
                    title: "Activity report rows to retain",
                    description: "Recommended: 500. Note: the Presence Report reconstructs each person's Home hours from these same rows, so its usable window is bounded by however much history this setting actually retains - raise this if you want the Presence Report's 90 day window to fill in further back.",
                    defaultValue: 500,
                    required: true,
                    submitOnChange: true

                input "debugLogging", "bool",
                    title: "Enable debug logging for 30 minutes",
                    defaultValue: false,
                    required: false,
                    submitOnChange: true

            }
        }
    }
}

def peoplePage(params = null) {
    initialiseState()
    return dynamicPage(name: "peoplePage", title: "User Configuration", install: false, uninstall: false) {
        section("<b>Status dashboard</b>") {
            href(name: "mainPageLinkFromPeople", title: "Back to status dashboard", description: "Return to Evaluation Status Summary and Guest Mode controls.", page: "mainPage")
            href(name: "advancedPageLinkFromPeople", title: "Advanced Configuration", description: "Third Party Services, weighting, IP, notifications and diagnostics.", page: "advancedConfigPage")
        }

            section("<b>People</b>") {
                paragraph responsiveUiCssHtml()
                paragraph "Add household members here. Use the Hubitat mobile app geolocation presence sensor as the primary signal. The phone IP is optional secondary evidence. Saved users remain on this page with Edit and Delete actions."
                Integer count = personCountValue()

                for (int i = 1; i <= count; i++) {
                    Boolean created = personCreatedValue(i)
                    Boolean editing = personEditingValue(i)
                    paragraph "<hr/><b>Person ${i}</b>"

                    if (created && !editing) {
                        paragraph personSavedSummaryHtml(i)
                        input "editPersonBtn${i}", "button",
                            title: "Edit Person ${i}",
                            submitOnChange: true
                        if (i > 1) {
                            input "deletePersonBtn${i}", "button",
                                title: "Delete Person ${i}",
                                submitOnChange: true
                        }
                    } else {
                        String nameSetting = personNameInputKey(i)
                        String presenceSetting = personPresenceInputKey(i)
                        String ipSetting = personIpInputKey(i)

                        input nameSetting, "text",
                            title: "Person ${i} name",
                            description: "Please enter known name.",
                            required: false,
                            submitOnChange: true

                        input ipSetting, "text",
                            title: "Phone IP address for person ${i}",
                            description: "Optional. One reserved phone IP address only. It is tested automatically after saving the person.",
                            required: false,
                            submitOnChange: true

                        paragraph personIpValidationHtml(i)
                        // submitOnChange must stay true: with it false, picking a device does
                        // not commit the value to settings, so the Save button's handler reads
                        // the old (usually empty) value and saves "none configured" - while the
                        // selection then appears bound on the next render, making it look like
                        // it saved. That silently broke adding a geolocation device through the
                        // edit flow; the create flow was unaffected because it binds the saved
                        // key directly rather than copying an edit key across on save.
                        input presenceSetting, "capability.presenceSensor",
                            title: "Hubitat mobile app geolocation presence sensor for person ${i}",
                            description: "Select the Hubitat mobile app phone geolocation device. Presence is validated when the person is saved.",
                            multiple: false,
                            required: false,
                            submitOnChange: true

                        paragraph personPresenceValidationHtml(i)

                        if (personHasAnyVisibleConfiguration(i)) {
                            input "savePersonBtn${i}", "button",
                                title: personSaveButtonLabel(i),
                                submitOnChange: true
                            if (editing) {
                                input "cancelEditPersonBtn${i}", "button",
                                    title: "Cancel Edit",
                                    submitOnChange: true
                            }
                        } else {
                            paragraph "Capture this person's details, then save the person."
                            if (editing) {
                                input "cancelEditPersonBtn${i}", "button",
                                    title: "Cancel Edit",
                                    submitOnChange: true
                            }
                        }
                    }
                }

                if (peopleReadyForAdd()) {
                    if (count < maxPeople()) {
                        input "addPersonBtn", "button",
                            title: "Add another user",
                            submitOnChange: true
                    } else {
                        paragraph "Maximum of ${maxPeople()} people configured."
                    }
                }
            }
    }
}

// ---------------- Lifecycle ----------------

void initialize(Boolean fromDeferredSetup = false) {
    initialiseState()
    // unschedule() ran before this, so any departure confirmation in flight has lost its schedule; drop it.
    state.remove("departureConfirm")

    // Do not automatically create the application main status child switch.
    // It is a deliberate stage-gate selected/created by the user first.
    if (!masterPresenceStatusConfigured()) {
        state.lastDecision = "Waiting for the application main status switch to be created or assigned"
        state.lastPingScheduled = "Blocked until the application main status switch is configured"
        logInfo(state.lastDecision)
        return
    }

    // Register the watchdog first, before anything else in this method that could
    // throw and prevent it from ever being reached. Direct hub verification (curl
    // against installedapp/statusJson) found this job simply wasn't running -
    // lastEvaluation only ever advanced on the ping's own 120s cycle, never on a
    // 60s cadence, and the reason string never once showed "evidence watchdog" -
    // despite scheduleEvidenceWatchdog() being called at the end of this method
    // exactly as written. Moving it to the top removes the entire class of "some
    // later statement in initialize() silently blocks this" risk, regardless of
    // what that statement turns out to be.
    scheduleEvidenceWatchdog()

    // Keep the page action fast. Guest switch creation and first evaluation are deferred
    // so the application switch setup click does not block the UI.
    if (!fromDeferredSetup) schedulePostMasterSetup()

    subscribeEvidenceDevices()

    if (debugLogging) runIn(1800, "disableDebugLogging", [overwrite: true])

    if (allConfiguredIps()) {
        state.lastPingScheduled = "First IP check scheduled at ${timestamp()}"
        // Also set nextPingDueMs here, not just in scheduleNextPing() - this is the
        // very first ping kickoff after (re)initialise, and it bypasses
        // scheduleNextPing() entirely. Without this, ensurePingScheduleNotStuck()
        // has nothing to compare against and can't tell if this initial runIn call
        // itself gets dropped, only drops that happen after at least one successful
        // ping cycle has already run.
        state.nextPingDueMs = now() + 2000L
        runIn(2, "runPingChecks", [overwrite: true])
    } else {
        state.lastPingScheduled = "No IP addresses configured"
        state.nextPingDueMs = 0L
    }

    Long until = (state.guestModeUntil ?: 0L) as Long
    if (until > now()) {
        Integer seconds = Math.max(1, Math.round((until - now()) / 1000.0) as Integer)
        runIn(seconds, "expireGuestMode", [overwrite: true])
    }

    runIn(4, "evaluateFromSchedule", [overwrite: true])
    if (!fromDeferredSetup) addHistory("initialised", "Presence Manager initialised")
    ensurePendingTransitionScheduled("initialise")
    logInfo("Initialised")
}

void subscribeEvidenceDevices() {
    List presenceDevices = allPresenceDevices()
    List switchDevices = allEvidenceSwitches()

    presenceDevices.each { dev ->
        subscribe(dev, "presence", genericEvidenceHandler)
        seedEvidenceTime(dev, "presence")
    }

    switchDevices.each { dev ->
        subscribe(dev, "switch", genericEvidenceHandler)
        seedEvidenceTime(dev, "switch")
    }

    subscribeOutputDeviceChanges()

    // Arrival hints (5.3.5): only the doors selected, and only their opening. Cleared setting, no subscription.
    asList(arrivalHintContacts).each { dev -> subscribe(dev, "contact.open", arrivalHintHandler) }

    def gm = existingGuestModeSwitchDevice()
    if (gm) {
        subscribe(gm, "switch", guestModeSwitchHandler)
        seedEvidenceTime(gm, "switch")
    }

    state.presenceSubscriptionSummary = presenceDevices ? presenceDevices.collect { it?.displayName ?: it?.id ?: "presence device" }.join(", ") : "none"
    state.switchSubscriptionSummary = switchDevices ? switchDevices.collect { it?.displayName ?: it?.id ?: "switch device" }.join(", ") : "none"
    state.lastSubscriptionRefresh = timestamp()
}

@SuppressWarnings("unused")
void refreshEvidenceSubscriptions() {
    unsubscribe()
    subscribeEvidenceDevices()
    addHistory("configuration", "Evidence subscriptions refreshed")
    evaluateOccupancy("evidence subscriptions refreshed")
}

void schedulePostMasterSetup() {
    if (!masterPresenceStatusConfigured()) return
    state.masterSetupPending = true
    runIn(1, "postMasterPresenceStatusSetup", [overwrite: true])
}

@SuppressWarnings("unused")
void postMasterPresenceStatusSetup() {
    if (!masterPresenceStatusConfigured()) return

    createOrUpdateGuestModeChildSwitch()
    state.masterSetupPending = false
    addHistory("configuration", "Deferred application switch setup completed")

    unsubscribe()
    unschedule()
    initialize(true)
}

// Bump this when adding a new state field to initialiseState() below, so
// existing installs re-run the sweep once and pick the new field up instead of
// skipping it forever on the guard.
Integer stateInitVersion() { return 1 }

// Sets a default for any state field that is still null. Guarded so the sweep runs
// once per install (and once more after stateInitVersion() is bumped), not on every
// evaluateOccupancy() call - once set, none of these fields can revert to null.
// Hub cost: with singleThreaded and plain state this reads the already-loaded state
// map in memory; it writes nothing after the first run. Before 5.3.0 each field was
// an atomicState round trip of the whole state map.
void initialiseState() {
    migrateStateStore()
    if (state.stateInitVersion == stateInitVersion()) {
        initialisePersonCreationState()
        initialisePersonEditingState()
        return
    }

    if (state.ipStatus == null) state.ipStatus = [:]
    if (state.evidenceTimes == null) state.evidenceTimes = [:]
    if (state.currentOccupancy == null) state.currentOccupancy = "unknown"
    if (state.currentConfidence == null) state.currentConfidence = 0
    if (state.pendingAction == null) state.pendingAction = ""
    if (state.pendingDueMs == null) state.pendingDueMs = 0L
    if (state.pendingReason == null) state.pendingReason = ""
    if (state.pendingConfidence == null) state.pendingConfidence = 0
    if (state.pendingEvidence == null) state.pendingEvidence = ""
    if (state.lastDecision == null) state.lastDecision = "No decision yet"
    if (state.lastEvaluation == null) state.lastEvaluation = ""
    if (state.lastEvaluationSummary == null) state.lastEvaluationSummary = ""
    if (state.lastChanged == null) state.lastChanged = ""
    if (state.lastIpValidation == null) state.lastIpValidation = ""
    if (state.lastPingStarted == null) state.lastPingStarted = ""
    if (state.lastPingScheduled == null) state.lastPingScheduled = ""
    if (state.guestModeUntil == null) state.guestModeUntil = 0L
    if (state.guestModeUntilText == null) state.guestModeUntilText = ""
    if (state.manualOverride == null) state.manualOverride = ""
    if (state.manualOverrideText == null) state.manualOverrideText = ""
    if (state.historyLog == null) state.historyLog = []
    if (state.personStatusSnapshot == null) state.personStatusSnapshot = [:]
    if (state.suppressNextGuestSwitchReportUntil == null) state.suppressNextGuestSwitchReportUntil = 0L
    if (state.suppressNextOutputReportUntil == null) state.suppressNextOutputReportUntil = 0L
    if (state.lastNotifiedOverallState == null) state.lastNotifiedOverallState = ""
    if (state.lastNotificationAttemptText == null) state.lastNotificationAttemptText = ""
    if (state.lastNotificationAttemptTime == null) state.lastNotificationAttemptTime = ""
    if (state.lastNotificationAttemptDevices == null) state.lastNotificationAttemptDevices = 0
    if (state.lastNotificationAcceptedCount == null) state.lastNotificationAcceptedCount = 0
    if (state.lastNotificationFailure == null) state.lastNotificationFailure = ""
    if (state.lastOverallCommittedState == null) state.lastOverallCommittedState = ""
    if (state.lastEvidenceEvent == null) state.lastEvidenceEvent = ""
    if (state.lastSubscriptionRefresh == null) state.lastSubscriptionRefresh = ""
    if (state.presenceSubscriptionSummary == null) state.presenceSubscriptionSummary = "none"
    if (state.switchSubscriptionSummary == null) state.switchSubscriptionSummary = "none"
    if (state.pendingScheduleStatus == null) state.pendingScheduleStatus = ""
    if (state.approximateAddress == null) state.approximateAddress = ""
    if (state.approximateAddressStatus == null) state.approximateAddressStatus = ""
    if (state.nextPingDueMs == null) state.nextPingDueMs = 0L
    initialisePersonCreationState()
    initialisePersonEditingState()
    state.stateInitVersion = stateInitVersion()
}

// ---------------- State store migration (5.3.0) ----------------
// 5.3.0 moved every key from atomicState to plain state (the app is now
// singleThreaded) and stores the Activity Report history in a compact form. On
// Hubitat both names normally share one store, so the copy below is expected to find
// nothing to do; it is here so a key that only atomicState holds is still carried over.

Integer stateStoreVersion() { return 2 }

List<String> keysMovedFromAtomicState() {
    return [
        "approximateAddress", "approximateAddressStatus", "currentConfidence", "currentOccupancy",
        "evidenceTimes", "evidenceWatchdogScheduleStatus", "guestModeUntil", "guestModeUntilText",
        "history", "ipStatus", "lastChanged", "lastDecision", "lastEvaluation", "lastEvaluationSummary",
        "lastEvidenceEvent", "lastIpValidation", "lastNotificationAcceptedCount", "lastNotificationAttemptDevices",
        "lastNotificationAttemptText", "lastNotificationAttemptTime", "lastNotificationFailure",
        "lastNotificationText", "lastNotificationTime", "lastNotifiedOverallState", "lastOverallCommittedState",
        "lastPingScheduled", "lastPingStarted", "lastSubscriptionRefresh", "manualDashboardSnapshotUntilMs",
        "manualOverride", "manualOverrideText", "masterSetupMessage", "masterSetupPending", "nextPingDueMs",
        "pendingAction", "pendingConfidence", "pendingDueMs", "pendingEvidence", "pendingPersonIpTestIndex",
        "pendingReason", "pendingScheduleStatus", "pendingSince", "personCreatedMap",
        "personCreationModelInitialised", "personEditingMap", "personStatusSnapshot",
        "presenceSubscriptionSummary", "stateInitVersion", "suppressNextGuestSwitchReportUntil",
        "suppressNextOutputReportUntil", "switchSubscriptionSummary", "thirdPartyStatusSnapshot"
    ]
}

// Runs once per install. (1) Copies any key state lacks from atomicState. (2) Converts
// the history rows from maps to compact strings (about a third of the size; the history
// was most of the 67 KB state). (3) Drops the raw ping text kept on each IP row, which
// nothing reads (it is still in the debug log).
// Hub cost: one state read per later execution (the version check). The first run reads
// atomicState only for keys state lacks, and rewrites the history once.
void migrateStateStore() {
    if (state.stateStoreVersion == stateStoreVersion()) return

    keysMovedFromAtomicState().each { String key ->
        if (state[key] == null) {
            def value = null
            try { value = atomicState[key] } catch (Throwable ignored) { }
            if (value != null) state[key] = value
        }
    }

    if (state.historyLog == null) {
        List legacy = (state.history ?: []) as List
        List<String> compact = []
        legacy.each { row ->
            if (row instanceof Map) {
                Map r = row as Map
                String msg = safeMessage((r.message ?: "").toString())
                String key = r.containsKey("dedupeKey") ? (r.dedupeKey ?: "").toString() : msg
                compact << encodeHistoryRow(historyRowTimeMs(r), safeMessage((r.type ?: "").toString()), msg, key)
            } else if (row != null) {
                compact << row.toString()
            }
        }
        state.historyLog = compact
    }
    state.remove("history")

    Map ipStatus = (state.ipStatus ?: [:]) as Map
    ipStatus.each { k, row -> if (row instanceof Map) (row as Map).remove("raw") }
    state.ipStatus = ipStatus

    state.stateStoreVersion = stateStoreVersion()
}

@SuppressWarnings("unused")
void disableDebugLogging() {
    try { app.updateSetting("debugLogging", [type: "bool", value: false]) } catch (Throwable ignored) { }
    logInfo("Debug logging disabled")
}

void subscribeOutputDeviceChanges() {
    def target = null
    try { target = outputDevice() } catch (Throwable ignored) { }
    if (!target) return

    try {
        subscribe(target, "switch", outputDeviceSwitchHandler)
        seedEvidenceTime(target, "switch")
    } catch (Throwable ignored) { }

    try {
        subscribe(target, "presence", outputDevicePresenceHandler)
        seedEvidenceTime(target, "presence")
    } catch (Throwable ignored) { }
}

void outputDeviceSwitchHandler(evt) {
    String value = (evt?.value ?: "").toString().toLowerCase()
    if (value == "on") externalOutputStateChanged("occupied", "main status switch changed to on")
    else if (value == "off") externalOutputStateChanged("empty", "main status switch changed to off")
}

void outputDevicePresenceHandler(evt) {
    String value = (evt?.value ?: "").toString().toLowerCase()
    if (value == "present") externalOutputStateChanged("occupied", "main status presence changed to present")
    else if (value == "not present" || value == "not_present" || value == "notpresent") externalOutputStateChanged("empty", "main status presence changed to not present")
}

// Echo suppression. When the app itself commands the main status device or the Guest
// Mode switch, the device's own event comes back to this app's handlers and must not
// be treated as a user action. Before 5.3.0 those handlers could run alongside the
// command and read an atomicState flag set a moment earlier, inside a 5 second window.
// With singleThreaded, the echo is queued until the commanding execution (and anything
// already queued ahead of it, such as a ping sweep) has finished, which can take longer
// than 5 seconds. So the window is now 30 seconds, and only an event carrying the value
// the app commanded is suppressed: a genuine change to the other value is never hidden.
Long echoSuppressWindowMs() { return 30000L }

// Hub cost: two in-memory state writes, saved with the execution's single state write.
void suppressOutputEcho(String occupancy) {
    state.suppressNextOutputReportUntil = now() + echoSuppressWindowMs()
    state.suppressNextOutputReportState = occupancy
}

// Hub cost: two in-memory state writes, saved with the execution's single state write.
void suppressGuestSwitchEcho(String switchValue) {
    state.suppressNextGuestSwitchReportUntil = now() + echoSuppressWindowMs()
    state.suppressNextGuestSwitchReportValue = switchValue
}

// Main status device switch or presence event. The app's own echo is suppressed (the
// child driver sends both a switch and a presence event for one command, so a matching
// echo does not use the suppression up; a different value clears it). Anything else
// re-runs the decision engine.
// Hub cost: reads two state keys from the state already loaded for this execution;
// a re-evaluation costs what evaluateOccupancy() costs.
void externalOutputStateChanged(String occupancyState, String reason) {
    String normalised = (occupancyState ?: "").toString().toLowerCase()
    Boolean windowOpen = (((state.suppressNextOutputReportUntil ?: 0L) as Long) > now())
    String expected = (state.suppressNextOutputReportState ?: "").toString()
    if (windowOpen && (!expected || expected == normalised)) {
        logDebug("Suppressed app-driven main status event: ${occupancyState} - ${reason}")
        return
    }
    if (windowOpen) state.suppressNextOutputReportUntil = 0L

    if (!(normalised in ["occupied", "empty"])) return

    // The main status/output device is an output mirror, not authoritative evidence.
    // An external off/not-present event on that device must not force Overall Away while any person
    // still has valid presence evidence. Re-run the normal decision engine instead so all user/IP,
    // third-party and Guest Mode evidence is respected, and departure delays still apply.
    state.lastDecision = "External main status change observed (${normalised}) - re-evaluating evidence instead of forcing state: ${reason}"
    logInfo(state.lastDecision)
    evaluateOccupancy("external main status change: ${reason}")
}

// ---------------- Event handlers ----------------

// Presence or third-party switch event: the main per-event path.
// Hub cost: with singleThreaded, the app's state is loaded once when this execution
// starts and written once when it ends, however many keys evaluateOccupancy() touches
// (before 5.3.0, about 40 whole-state atomicState round trips per event).
void genericEvidenceHandler(evt) {
    updateEvidenceTime(evt?.device, evt?.name)
    state.lastEvidenceEvent = "${timestamp()} - ${evt?.device?.displayName ?: 'device'} ${evt?.name ?: 'attribute'}=${evt?.value ?: ''}"
    logDebug("Evidence event: ${evt?.device?.displayName} ${evt?.name}=${evt?.value}")
    if (evt?.name == "presence") departureConfirmOnPresenceEvent(evt?.device, (evt?.value ?: "").toString())
    evaluateOccupancy("evidence event: ${evt?.device?.displayName} ${evt?.value}")
}

// Guest Mode switch event. The app's own echo (the value it just commanded) is
// suppressed once; any event inside the window ends the window, as before.
// Hub cost: state loaded once and written once for the execution (was ~10 atomicState
// round trips plus evaluateOccupancy()'s).
void guestModeSwitchHandler(evt) {
    updateEvidenceTime(evt?.device, evt?.name)
    String value = (evt?.value ?: "").toString()
    Boolean windowOpen = (((state.suppressNextGuestSwitchReportUntil ?: 0L) as Long) > now())
    String expected = (state.suppressNextGuestSwitchReportValue ?: "").toString()
    Boolean suppressReport = windowOpen && (!expected || expected == value)

    if (value == "off") {
        state.guestModeUntil = 0L
        state.guestModeUntilText = ""
        unschedule("expireGuestMode")
        if (!suppressReport) {
            addHistory("guest mode", "Guest Mode ended from child switch")
            notifyAll("Guest Mode Off")
        }
    } else if (value == "on") {
        if (!suppressReport) {
            Integer hours = guestModeDurationHoursValue()
            state.guestModeUntil = now() + (hours * 60L * 60L * 1000L)
            state.guestModeUntilText = formatEpochMs((state.guestModeUntil ?: 0L) as Long)
            Integer seconds = Math.max(1, hours * 60 * 60)
            runIn(seconds, "expireGuestMode", [overwrite: true])
            addHistory("guest mode", "Guest Mode started from child switch until ${state.guestModeUntilText}")
            notifyAll(guestModeOnNotificationText())
        }
    }

    if (windowOpen) state.suppressNextGuestSwitchReportUntil = 0L
    logDebug("Guest Mode switch event: ${evt?.device?.displayName} ${evt?.name}=${evt?.value}")
    evaluateOccupancy("Guest Mode switch ${value}")
}

@SuppressWarnings("unused")
void evaluateFromSchedule() {
    evaluateOccupancy("scheduled evaluation")
}

// Was a self-rescheduling runIn chain (each run had to call scheduleEvidenceWatchdog()
// again to keep going) - exactly the single-point-of-failure pattern this watchdog
// exists to protect other schedules against. If Hubitat ever dropped that one runIn
// callback, the watchdog itself died silently, taking down ping-stuck detection,
// Guest Mode expiry detection AND the periodic evaluateOccupancy() call that would
// otherwise catch a pending person status change even with no new device events -
// everything downstream goes quiet at once with nothing left to notice or recover it.
// runEvery5Minutes() registers a persistent recurring job at the platform level
// instead: it doesn't need to be re-armed by a successful prior run, so one failed
// or exception-interrupted execution doesn't take the next one down with it.
//
// Interval was 1 minute originally, dropped to 5 because this watchdog was by far
// the app's largest CPU cost on the hub - everything it calls (a full evidence
// re-evaluation across every person) was running 1,440 times a day. Nothing it
// guards needs minute-level detection: a dropped ping schedule or a stuck Guest
// Mode timer is a failure measured in hours, so noticing it within 5 minutes
// rather than 1 costs nothing real. The ping cycle also calls evaluateOccupancy()
// on its own schedule, offset from this one, so pending person status changes
// still get re-checked well inside recordUserStatusChanges()'s departure-hold
// window rather than only every 5 minutes.
void scheduleEvidenceWatchdog() {
    if (!masterPresenceStatusConfigured()) return
    try {
        runEvery5Minutes("evaluateEvidenceWatchdog")
        state.evidenceWatchdogScheduleStatus = "Registered at ${timestamp()}"
    } catch (Throwable t) {
        state.evidenceWatchdogScheduleStatus = "Failed to register at ${timestamp()}: ${t.message}"
        logWarn(state.evidenceWatchdogScheduleStatus)
    }
}

@SuppressWarnings("unused")
void evaluateEvidenceWatchdog() {
    ensurePingScheduleNotStuck()
    ensureGuestModeExpiryNotStuck()
    evaluateOccupancy("evidence watchdog")
}

// Same failure class as the ping schedule above: three call sites schedule
// expireGuestMode() via a single unprotected runIn (startGuestMode(),
// guestModeSwitchHandler(), and the resume-after-restart path in initialize()),
// and if Hubitat drops that callback, guestModeActive() stays true forever - not
// because state.guestModeUntil is wrong (that correctly falls into the past),
// but because guestModeActive() also treats the child switch's live "on" state as
// sufficient on its own, and only expireGuestMode() ever turns that switch off.
// So a single missed runIn silently holds the house "occupied" via Guest Mode
// indefinitely, past its intended duration, with nothing else positioned to
// notice. Reuses state.guestModeUntil directly rather than tracking a
// separate due-time field, since that's already exactly the expiry deadline.
void ensureGuestModeExpiryNotStuck() {
    Long until = (state.guestModeUntil ?: 0L) as Long
    if (until <= 0L) return
    Long graceMs = 60000L
    if (now() <= (until + graceMs)) return

    def gm = existingGuestModeSwitchDevice()
    Boolean switchStillOn = gm && safeCurrentValue(gm, "switch") == "on"
    if (switchStillOn) {
        state.lastDecision = "Guest Mode expiry was overdue - watchdog forced expiry at ${timestamp()}"
        expireGuestMode()
    } else {
        // Switch is already off (e.g. it was manually toggled through a path that
        // didn't also clear the timer) - just clear the stale deadline, don't
        // re-run expireGuestMode()'s notification/history side effects a second
        // time for something that already happened.
        state.guestModeUntil = 0L
        state.guestModeUntilText = ""
    }
}

// scheduleNextPing()'s runIn call has no backup, unlike the pending-transition
// scheduling above, which was given a watchdog specifically because Hubitat's
// scheduler is known to occasionally just fail to fire a runIn callback with no
// error. If that ever happens to the ping reschedule, IP checks silently stop:
// nothing re-triggers them, ipStatus ages past its freshness window for scoring
// purposes while still displaying its last (now stale) result, and a person can
// drop toward 0% and show Departed despite the dashboard's raw columns still
// showing a positive reading, indefinitely, until something forces a fresh sweep.
// This runs on the existing evidence watchdog cycle rather than its own
// separate runIn chain (which would need the same protection anyway), and only
// forces a recovery sweep once a ping is overdue by more than one full extra
// interval, so normal scheduling jitter doesn't trigger it needlessly.
void ensurePingScheduleNotStuck() {
    if (!allConfiguredIps()) return
    Long dueMs = (state.nextPingDueMs ?: 0L) as Long
    if (dueMs <= 0L) return
    Long graceMs = Math.max(60000L, pingIntervalValue() * 1000L)
    if (now() > (dueMs + graceMs)) {
        state.lastPingScheduled = "Ping schedule was overdue by more than ${(graceMs / 1000L) as Long}s - watchdog triggered a recovery sweep at ${timestamp()}"
        runPingChecks()
    }
}

void ensurePendingTransitionScheduled(String reason = "ensure pending transition") {
    String pending = (state.pendingAction ?: "").toString().toLowerCase()
    if (!(pending in ["occupied", "empty"])) return

    Long dueMs = pendingDueMsValue()
    if (dueMs <= 0L) return

    Long remainingMs = dueMs - now()
    if (remainingMs <= 0L) {
        state.pendingScheduleStatus = "Pending ${pending} is due; watchdog queued at ${timestamp()} - ${reason}"
        runIn(1, "pendingTransitionWatchdog", [overwrite: true])
        return
    }

    Integer seconds = Math.max(1, Math.ceil((remainingMs as Double) / 1000D) as Integer)
    if (pending == "occupied") runIn(seconds, "setOccupiedScheduled", [overwrite: true])
    else runIn(seconds, "setEmptyScheduled", [overwrite: true])

    runIn(seconds + 5, "pendingTransitionWatchdog", [overwrite: true])
    state.pendingScheduleStatus = "Pending ${pending} ensured for ${seconds} seconds at ${timestamp()} - ${reason}"
}

@SuppressWarnings("unused")
void pendingTransitionWatchdog() {
    if (!processExpiredPendingActionIfDue("pending transition watchdog")) {
        ensurePendingTransitionScheduled("pending transition watchdog")
    }
}

Boolean processExpiredPendingActionIfDue(String reason = "expired pending action") {
    String pending = (state.pendingAction ?: "").toString().toLowerCase()
    if (!(pending in ["occupied", "empty"])) return false

    Long dueMs = pendingDueMsValue()
    if (dueMs <= 0L || now() < dueMs) return false

    if (state.processingExpiredPendingAction == true) return false
    state.processingExpiredPendingAction = true
    try {
        state.pendingScheduleStatus = "Processing expired pending ${pending} at ${timestamp()} - ${reason}"
        if (pending == "occupied") setOccupiedScheduled()
        else setEmptyScheduled()
        return true
    } finally {
        state.processingExpiredPendingAction = false
    }
}

// ---------------- IP ping ----------------

// The scheduled IP check, one address per execution (5.3.1). NetworkUtils.ping blocks for every ping it sends, and an
// address that does not answer (a sleeping phone) holds the execution for each timeout. Since 5.3.0 the app is
// singleThreaded, so a whole sweep in one execution would hold every presence event behind it; HAI measured 7.1 s a run.
// Now each address is pinged in its own short execution, presence events run in between, and the evaluation runs once,
// after the last address, exactly as before. The manual dashboard refresh still sweeps in one go, because its page shows
// the result straight away.
// Hub cost: per execution, one address's pings plus one small state write (state.pingSweep); per sweep, one evaluation.
@SuppressWarnings("unused")
void runPingChecks() {
    List<String> ips = allConfiguredIps()
    if (!ips) { runPingChecksInternal(false, "IP check"); return }
    state.lastPingStarted = timestamp()
    // Holds off ensurePingScheduleNotStuck while the sweep runs: allow each address its full timeout.
    state.nextPingDueMs = now() + 60000L + (ips.size() * pingCountValue() * 5000L)
    state.pingSweep = [ips: ips, i: 0, status: [:], t: now()]
    runPingStep()
}

// One address of the scheduled sweep; the next is a separate execution so other events can run in between.
@SuppressWarnings("unused")
void runPingStep() {
    Map sweep = state.pingSweep instanceof Map ? (Map) state.pingSweep : null
    if (sweep == null) return
    List ips = (List) (sweep.ips ?: [])
    int i = (sweep.i ?: 0) as int
    Map had = (state.ipStatus ?: [:]) as Map
    Map done = new LinkedHashMap((Map) (sweep.status ?: [:]))
    if (i < ips.size()) {
        String ip = ips[i] as String
        done[ip] = pingIpAddress(ip, (had[ip] ?: [:]) as Map)
        if (((Map) done[ip]).lastReachable == true) cancelDepartureConfirmForIp(ip, "answered the scheduled IP check")
        i++
    }
    if (i < ips.size()) {
        state.pingSweep = [ips: ips, i: i, status: done, t: sweep.t, hint: sweep.hint, round: sweep.round]
        runInMillis(200, "runPingStep", [overwrite: true])
        return
    }
    state.remove("pingSweep")
    if (sweep.hint) { finishArrivalHintSweep(done, sweep.hint.toString(), (sweep.round ?: 0) as int); return }
    // A departure confirmation (5.3.4) may have pinged an address after this sweep did; keep the newer row.
    Map current = (state.ipStatus ?: [:]) as Map
    done.keySet().toList().each { k ->
        Map c = current[k] instanceof Map ? (Map) current[k] : null
        Map d = done[k] instanceof Map ? (Map) done[k] : null
        if (c && d && longValue(c.lastCheckedMs, 0L) > longValue(d.lastCheckedMs, 0L)) done[k] = c
    }
    state.ipStatus = done
    evaluateOccupancy("IP check", false)
    scheduleNextPing()
}

// ---------------- Arrival hints (5.3.5) ----------------
// A door opening means "look now", not "someone is home". It starts a short sweep of only the addresses of people who
// are not home, on the same one-address-per-execution steps as the scheduled check, and adds no evidence or score of its
// own: only a phone that answers marks its person home, through the normal IP evidence. The regular schedule is not
// touched: the hint never calls runPingChecks or scheduleNextPing, and never changes nextPingDueMs.
// - A scheduled sweep running is never replaced; that look is skipped and the next follow-up runs (it pings everyone).
// - The hint looks again every 30 s, up to 4 more times, while anyone with an address is still away.
// - A scheduled sweep that starts while a hint sweep runs replaces it (it pings everyone anyway).
// - Departure confirmation (5.3.4) is unaffected: its person still counts as home, so is not in the hint sweep, and
//   the hint's results are merged keeping whichever row was pinged last, as the scheduled sweep does.
// State: state.lastArrivalHintMs (one number) plus the existing state.pingSweep while a hint sweep runs; follow-ups
// carry the door and round in their runIn data, not in state.
// Hub cost: one tiny execution per door opening; while someone is away, at most one hint per 60 s of door activity,
// each up to 5 looks over about 2 minutes, one ping per away address per look (an address that was not answering gets one ping) and one evaluation. Nothing reads
// every device, rule or app.

Long arrivalHintMinGapMs() { return 60000L }
// A phone often rejoins Wi-Fi a minute or two after the door opens (8 Dec: about 108 s after the garage door), so one
// look at the moment the door opens would usually miss it. The hint looks again every 30 s, up to 4 more times
// (about 2 minutes in all), and stops as soon as nobody with an address is away.
Integer arrivalHintFollowUps() { return 4 }
Integer arrivalHintFollowUpSeconds() { return 30 }

// Addresses of the people who are not home, from the last evaluation.
List<String> arrivalHintAwayIps() {
    Map snapshot = (state.personStatusSnapshot ?: [:]) as Map
    List<String> ips = []
    personProfiles().each { Map p ->
        def snap = snapshot["person${p.index}"]
        Boolean home = (snap instanceof Map) && ((Map) snap).liveStatus == "Home"
        if (!home) ips.addAll((p.ips ?: []) as List)
    }
    return ips.unique()
}

void arrivalHintHandler(evt) {
    Long nowMs = now()
    if (nowMs - longValue(state.lastArrivalHintMs, 0L) < arrivalHintMinGapMs()) return
    List<String> ips = arrivalHintAwayIps()
    if (!ips) return
    state.lastArrivalHintMs = nowMs
    String door = (evt?.device?.displayName ?: "a door").toString()
    logInfo("Arrival hint: ${door} opened; checking ${ips.size()} away address(es) now and for about 2 minutes")
    startArrivalHintRound(door, 0, ips)
}

// One look. A scheduled sweep is never replaced (a stuck one is ensurePingScheduleNotStuck's job); a hint sweep that has
// run over 2 minutes is treated as stuck and replaced. If a sweep is running, this round is skipped and the next follows.
void startArrivalHintRound(String door, int round, List<String> ips) {
    Long nowMs = now()
    Map running = state.pingSweep instanceof Map ? (Map) state.pingSweep : null
    if (running != null && (!running.hint || nowMs - longValue(running.t, 0L) < 120000L)) {
        scheduleArrivalHintFollowUp(door, round)
        return
    }
    state.pingSweep = [ips: ips, i: 0, status: [:], t: nowMs, hint: door, round: round]
    // The next look is scheduled now, not when this one finishes, so the chain carries on even if a scheduled sweep
    // takes this one over. Each look re-reads who is away and stops when nobody is.
    scheduleArrivalHintFollowUp(door, round)
    // Deferred, so the door event itself returns at once instead of waiting on the first ping.
    runInMillis(1, "runPingStep", [overwrite: true])
}

void scheduleArrivalHintFollowUp(String door, int round) {
    if (round >= arrivalHintFollowUps()) return
    runIn(arrivalHintFollowUpSeconds(), "arrivalHintFollowUp", [overwrite: true, data: [door: door, round: round + 1]])
}

@SuppressWarnings("unused")
void arrivalHintFollowUp(Map data) {
    String door = (data?.door ?: "a door").toString()
    int round = (data?.round ?: 1) as int
    List<String> ips = arrivalHintAwayIps()
    if (!ips) return
    startArrivalHintRound(door, round, ips)
}

// Merge the hint sweep's rows into ipStatus (it pinged only some addresses), keeping whichever row is newer.
void finishArrivalHintSweep(Map done, String door, int round) {
    Map merged = new LinkedHashMap((Map) (state.ipStatus ?: [:]))
    done.each { k, d ->
        Map c = merged[k] instanceof Map ? (Map) merged[k] : null
        if (!(c && d instanceof Map && longValue(c.lastCheckedMs, 0L) > longValue(((Map) d).lastCheckedMs, 0L))) merged[k] = d
    }
    state.ipStatus = merged
    evaluateOccupancy("IP check after ${door} opened", false)
}

void runManualDashboardRefresh() {
    // This is deliberately separate from the scheduled handler. It runs the same
    // complete ping sweep but evaluates the just-completed result immediately,
    // including a first failed sweep, for the manual dashboard action only.
    runPingChecksInternal(true, "manual dashboard refresh")
    markManualDashboardSnapshot()
}

// Hub cost: reads and writes state.ipStatus in memory; one state load and one write for
// the whole sweep and the evaluation it triggers. With singleThreaded, other events
// queue behind the sweep while it pings (pingCount pings per configured IP).
void runPingChecksInternal(Boolean manualSingleSweepIp, String reason) {
    List<String> ips = allConfiguredIps()
    state.lastPingStarted = timestamp()

    if (!ips) {
        state.ipStatus = [:]
        state.lastPingScheduled = "No IP addresses configured"
        evaluateOccupancy(reason, manualSingleSweepIp == true)
        return
    }

    Map status = (state.ipStatus ?: [:]) as Map
    Map newStatus = [:]

    ips.each { String ip ->
        Map row = pingIpAddress(ip, (status[ip] ?: [:]) as Map)
        newStatus[ip] = row
        if (row.lastReachable == true) cancelDepartureConfirmForIp(ip, "answered the IP check")
    }

    state.ipStatus = newStatus
    evaluateOccupancy(reason, manualSingleSweepIp == true)
    scheduleNextPing()
}

void markManualDashboardSnapshot() {
    // Hubitat dynamic pages can render more than once around a button action. A
    // short timestamp window is repeat-safe, unlike a one-use Boolean flag that
    // could be consumed by an intermediate render before the table is displayed.
    state.manualDashboardSnapshotUntilMs = now() + 30000L
}

Boolean manualDashboardSnapshotActive() {
    Long untilMs = (state.manualDashboardSnapshotUntilMs ?: 0L) as Long
    return untilMs > 0L && now() <= untilMs
}

// Hub cost: no state access; the caller stores the returned row.
// fullCount (5.3.4, departure confirmation): send the remaining pings after an unanswered first one even when the
// address was not answering last time.
Map pingIpAddress(String ip, Map existingRow = [:], Boolean fullCount = false) {
    Map row = (existingRow ?: [:]) as Map
    Boolean reachable = false
    String packetLoss = ""
    String errorText = ""
    String raw = ""
    Integer packetsReceived = null
    Integer packetsTransmitted = null
    Integer averageMs = null

    try {
        // One ping first (5.3.2). Any reply means reachable, whatever the count, so a device that answers is settled by one
        // ping; only one that does not answer gets the remaining pings. Same verdict as before, but a reachable phone
        // costs one round trip instead of pingCount pings about a second apart (HAI measured 2.5 s a run after 5.3.1).
        // Hub cost: one ping per reachable address per sweep; unchanged for an address that does not answer.
        Integer wanted = pingCountValue()
        def pingData = hubitat.helper.NetworkUtils.ping(ip, 1)
        raw = pingData?.toString() ?: ""
        Map parsed = parsePingOutcome(pingData, raw)
        // The remaining pings only when the address answered last time (5.3.3): they exist to confirm that a device which
        // was home has really stopped answering, before it counts towards Away. An address that was already not answering
        // (a phone that is out) gets one ping per sweep; the failure count and departure delay still decide Away as before.
        // HAI measured 5.3.2 at 3.4 s a run, mostly unanswered pings waiting out their timeouts.
        // Hub cost: one ping per address per sweep, except pingCount pings for an address that has just stopped answering.
        boolean wasReachable = ((existingRow ?: [:]).lastResult ?: '') == 'reachable'
        if (parsed.reachable != true && wanted > 1 && (wasReachable || fullCount == true)) {
            pingData = hubitat.helper.NetworkUtils.ping(ip, wanted - 1)
            raw = pingData?.toString() ?: ""
            parsed = parsePingOutcome(pingData, raw)
        }
        reachable = parsed.reachable == true
        packetLoss = (parsed.packetLoss ?: "").toString()
        packetsReceived = parsed.packetsReceived instanceof Integer ? parsed.packetsReceived as Integer : null
        packetsTransmitted = parsed.packetsTransmitted instanceof Integer ? parsed.packetsTransmitted as Integer : null
        averageMs = parsed.averageMs instanceof Integer ? parsed.averageMs as Integer : null

        if (!parsed.confident) errorText = "Ping result parsed with low confidence"
    } catch (Throwable t) {
        reachable = false
        errorText = safeMessage(t.message)
    }

    row.ip = ip
    row.lastChecked = timestamp()
    row.lastCheckedMs = now()
    row.packetLoss = packetLoss
    row.packetsReceived = packetsReceived
    row.packetsTransmitted = packetsTransmitted
    row.averageMs = averageMs
    row.lastReachable = reachable
    row.lastResult = reachable ? "reachable" : "unreachable"
    row.error = errorText
    // The raw ping text is no longer kept on the row (5.3.0): nothing reads it, and it
    // rode on every state load. It is still in the debug log line below.
    row.remove("raw")

    if (reachable) {
        row.failureCount = 0
        row.lastSuccess = timestamp()
        row.lastSuccessMs = now()
    } else {
        row.failureCount = ((row.failureCount ?: 0) as Integer) + 1
        row.lastFailure = timestamp()
    }

    logDebug("Ping ${ip}: result=${row.lastResult}, rx=${packetsReceived}, tx=${packetsTransmitted}, loss=${packetLoss ?: 'unknown'}, avgMs=${averageMs}, failures=${row.failureCount}, error=${errorText}, raw=${raw}")
    return row
}

void scheduleNextPing() {
    if (!allConfiguredIps()) {
        state.lastPingScheduled = "No IP addresses configured"
        state.nextPingDueMs = 0L
        return
    }

    Integer seconds = pingIntervalValue()
    state.lastPingScheduled = "Next IP check scheduled in ${seconds} seconds at ${timestamp()}"
    state.nextPingDueMs = now() + (seconds * 1000L)
    runIn(seconds, "runPingChecks", [overwrite: true])
}

// ---------------- Departure confirmation (5.3.4) ----------------
// "The app could be wrong. A ping is a very discrete second guess." When a person's phone-app presence device reports
// 'not present' while their network evidence still says home, the phone is pinged three times over two minutes
// (at about 1 s, 61 s and 121 s, full pingCount each) before the departure is believed. Until then the person's IP
// evidence counts as home. Any answer ends it (person stays home); three misses end it and the normal logic decides,
// with the departure delay applying as before. A 'present' from the phone app, or the address answering a normal
// sweep, cancels it. People without an IP are unchanged.
// State: state.departureConfirm = ["<person index>": [u: pending-until ms, n: attempts done]], written with the rest of
// the execution's state. One schedule name, departureConfirmStep, with overwrite: each step re-arms it for the
// earliest attempt still due, so several people can be confirmed at once on that one name.
// Log lines only (not Activity Report rows), so the history does not grow with each check.
// Hub cost: per departure event, up to 3 short executions, each one person's address(es) at pingCount pings
// (about 9 s worst case in total), plus one evaluation at the end. No periodic schedule.

Long departureConfirmWindowMs() { return 180000L }
Long departureConfirmSpacingMs() { return 60000L }
Integer departureConfirmAttempts() { return 3 }

Map departureConfirmMap() {
    return state.departureConfirm instanceof Map ? new LinkedHashMap((Map) state.departureConfirm) : [:]
}

void storeDepartureConfirmMap(Map m) {
    if (m) state.departureConfirm = m
    else {
        state.remove("departureConfirm")
        unschedule("departureConfirmStep")
    }
}

Boolean departureConfirmActive(Integer index) {
    if (index == null || !(state.departureConfirm instanceof Map)) return false
    def e = ((Map) state.departureConfirm)[index.toString()]
    return (e instanceof Map) && longValue(((Map) e).u, 0L) >= now()
}

// When the next attempt for an entry is due: start + 1 s + 60 s per attempt already made.
Long departureConfirmNextDueMs(Map e) {
    Long start = longValue(e.u, 0L) - departureConfirmWindowMs()
    Integer n = (e.n ?: 0) as Integer
    return start + 1000L + (n * departureConfirmSpacingMs())
}

// Persons (indexes) whose saved presence devices include this device.
List<Integer> personIndexesForPresenceDevice(dev) {
    List<Integer> found = []
    if (!dev) return found
    String devId = dev.id?.toString()
    Integer count = personCountValue()
    for (int i = 1; i <= count; i++) {
        if (!personCreatedValue(i)) continue
        if (asList(settings["presenceDevices${i}"]).any { it?.id?.toString() == devId }) found << i
    }
    return found
}

// Called from genericEvidenceHandler for presence events, before the evaluation.
void departureConfirmOnPresenceEvent(dev, String value) {
    if (!(value in ["present", "not present"])) return
    List<Integer> owners = personIndexesForPresenceDevice(dev)
    if (!owners) return
    Map m = departureConfirmMap()
    Boolean changed = false
    Boolean started = false
    Map ipStatus = (state.ipStatus ?: [:]) as Map
    owners.each { Integer idx ->
        String key = idx.toString()
        if (value == "present") {
            if (m.containsKey(key)) {
                m.remove(key)
                changed = true
                logInfo("Departure check: ${personDisplayNameForIndex(idx)}: phone app says present again; departure check cancelled")
            }
            return
        }
        if (m.containsKey(key) && departureConfirmActive(idx)) return
        List<String> ips = configuredIpsForPerson(idx)
        if (!ips) return
        // Only a person the network currently counts as home needs the second guess; one already not answering
        // gets no confirmation, so it can never make an absent person look present.
        if (!ips.any { String ip -> ipIsReachableAndFresh((ipStatus[ip] ?: null) as Map) }) return
        m[key] = [u: now() + departureConfirmWindowMs(), n: 0]
        changed = true
        started = true
        logInfo("Departure check: ${personDisplayNameForIndex(idx)}: phone app says not present; checking the phone on the network before believing it")
    }
    if (!changed) return
    storeDepartureConfirmMap(m)
    if (started) runIn(1, "departureConfirmStep", [overwrite: true])
}

// One attempt for the person whose attempt is due first; then re-arms for the next due attempt.
@SuppressWarnings("unused")
void departureConfirmStep() {
    Map m = departureConfirmMap()
    if (!m) return
    String key = null
    Long due = Long.MAX_VALUE
    m.each { k, e ->
        if (e instanceof Map) {
            Long d = departureConfirmNextDueMs((Map) e)
            if (d < due) { due = d; key = k.toString() }
        }
    }
    if (key == null) { storeDepartureConfirmMap([:]); return }
    if (due > now() + 1000L) { scheduleDepartureConfirmStep(m); return }

    Integer idx = key as Integer
    String name = personDisplayNameForIndex(idx)
    List<String> ips = configuredIpsForPerson(idx)
    Map ipStatus = (state.ipStatus ?: [:]) as Map
    Boolean answered = false
    for (String ip : ips) {
        Map row = pingIpAddress(ip, (ipStatus[ip] ?: [:]) as Map, true)
        ipStatus[ip] = row
        if (row.lastReachable == true) { answered = true; break }
    }
    state.ipStatus = ipStatus
    Map e = (Map) m[key]
    Integer n = ((e.n ?: 0) as Integer) + 1

    if (answered || !ips) {
        m.remove(key)
        storeDepartureConfirmMap(m)
        if (ips) logInfo("Departure check: ${name}: phone answered on the network (attempt ${n}); staying home")
        scheduleDepartureConfirmStep(m)
        evaluateOccupancy("departure check: ${name} answered")
        return
    }
    if (n >= departureConfirmAttempts()) {
        m.remove(key)
        storeDepartureConfirmMap(m)
        logInfo("Departure check: ${name}: phone did not answer ${n} network checks; departure goes ahead under the normal delay")
        scheduleDepartureConfirmStep(m)
        evaluateOccupancy("departure check: ${name} not answering")
        return
    }
    m[key] = [u: e.u, n: n]
    storeDepartureConfirmMap(m)
    scheduleDepartureConfirmStep(m)
}

void scheduleDepartureConfirmStep(Map m) {
    if (!m) return
    Long due = Long.MAX_VALUE
    m.each { k, e -> if (e instanceof Map) due = Math.min(due, departureConfirmNextDueMs((Map) e)) }
    if (due == Long.MAX_VALUE) return
    Integer seconds = Math.max(1, Math.ceil(((due - now()) as Double) / 1000D) as Integer)
    runIn(seconds, "departureConfirmStep", [overwrite: true])
}

// A normal check reached the address: cancel the confirmation of every person who has it.
void cancelDepartureConfirmForIp(String ip, String why) {
    if (!(state.departureConfirm instanceof Map)) return
    Map m = departureConfirmMap()
    Boolean changed = false
    m.keySet().toList().each { k ->
        Integer idx = k as Integer
        if (ip in configuredIpsForPerson(idx)) {
            m.remove(k)
            changed = true
            logInfo("Departure check: ${personDisplayNameForIndex(idx)}: phone ${why}; departure check cancelled")
        }
    }
    if (changed) storeDepartureConfirmMap(m)
}

// Safety net if a step never fires: past its pending-until time an entry no longer holds the IP evidence; drop it.
void pruneExpiredDepartureConfirms() {
    if (!(state.departureConfirm instanceof Map)) return
    Map m = departureConfirmMap()
    Long nowMs = now()
    List expired = m.findAll { k, e -> !(e instanceof Map) || longValue(((Map) e).u, 0L) < nowMs }.collect { it.key }
    if (!expired) return
    expired.each { m.remove(it) }
    storeDepartureConfirmMap(m)
}

// ---------------- Decision engine ----------------

// The decision engine, run for every evidence event, ping sweep and watchdog tick.
// Hub cost: works on the state loaded once for this execution; the state is written
// once when the execution ends. Before 5.3.0 this function alone made 23 atomicState
// touches, each a read or write of the whole state map, plus those of its callees.
void evaluateOccupancy(String reason = "evaluation", Boolean manualSingleSweepIp = false) {
    initialiseState()

    if (processExpiredPendingActionIfDue("before ${reason}")) return
    pruneExpiredDepartureConfirms()

    Map result = evaluateAllEvidence(manualSingleSweepIp == true)
    state.lastEvaluation = timestamp()
    state.lastEvaluationSummary = result.summary ?: ""
    recordUserStatusChanges(result)
    recordThirdPartyStatusChanges(result)
    syncPersonOutputDevices()

    if (manualOverrideActive()) {
        state.pendingAction = ""
        unschedule("setOccupiedScheduled")
        unschedule("setEmptyScheduled")
        String override = manualOverrideValue()
        if (override == "occupied") setOccupied("manual Force Home override - ${reason}", 100, "Manual Override")
        else if (override == "empty") setEmpty("manual Force Away override - ${reason}", 0, "Manual Override")
        return
    }

    if (result.guestModeActive == true) {
        state.pendingAction = ""
        unschedule("setEmptyScheduled")
        scheduleOccupied("Guest Mode active - ${reason}", 100, "Guest Mode")
        return
    }

    if (result.hasConfiguredPresenceSources != true) {
        state.pendingAction = ""
        unschedule("setOccupiedScheduled")
        unschedule("setEmptyScheduled")
        state.currentOccupancy = "pending_config"
        state.currentConfidence = 0
        state.lastDecision = "Pending user and 3rd party systems configuration - ${reason}"
        state.lastChanged = timestamp()
        state.lastNotifiedOverallState = ""
        logDebug(state.lastDecision)
        return
    }

    String committed = committedOccupancyState()

    if (result.occupied == true) {
        state.pendingAction = ""
        state.pendingDueMs = 0L
        unschedule("setEmptyScheduled")
        unschedule("pendingTransitionWatchdog")
        if (committed == "occupied") {
            state.lastDecision = "Holding Home - ${reason}; ${result.summary}"
            logDebug(state.lastDecision)
        } else {
            scheduleOccupied(reason, result.confidence as Integer, result.bestEvidence ?: "")
        }
        return
    }

    if (result.allAbsent == true) {
        unschedule("setOccupiedScheduled")
        if (committed == "empty") {
            state.pendingAction = ""
            state.pendingDueMs = 0L
            unschedule("setEmptyScheduled")
            unschedule("pendingTransitionWatchdog")
            state.lastDecision = "Holding Away - ${reason}; ${result.summary}"
            logDebug(state.lastDecision)
        } else {
            scheduleEmpty(reason, result.confidence as Integer, result.bestEvidence ?: "")
        }
        return
    }

    // Defensive fallback only: with the current evaluateAllEvidence() formulas,
    // result.occupied and result.allAbsent are exact complements of each other
    // (occupied == false always implies allAbsent == true), so this branch cannot
    // currently be reached. Left in place in case a future change to the evidence
    // model introduces a genuine "mixed" state, rather than falling through silently.
    state.pendingAction = ""
    state.lastDecision = "Holding previous state - ${reason}; ${result.summary}"
    addHistory("hold", state.lastDecision)
    logDebug(state.lastDecision)
}

Map evaluateAllEvidence(Boolean manualSingleSweepIp = false) {
    List<Map> people = personProfiles().collect { evaluatePerson(it as Map, manualSingleSweepIp == true) }
    Integer bestPersonScore = people ? (people.collect { (it.score ?: 0) as Integer }.max() as Integer) : 0
    List presentPeople = people.findAll { (it.present == true) }

    Map household = evaluateHouseholdEvidence()
    Map guest = evaluateGuestEvidence()
    Boolean gmActive = guest.modeActive == true

    Integer confidence = [bestPersonScore, household.score ?: 0, guest.score ?: 0].max() as Integer
    Boolean occupied = gmActive || presentPeople || household.present == true || guest.present == true

    Boolean allPeopleAbsent = people ? people.every { it.present != true } : true
    Boolean allAbsent = !gmActive && allPeopleAbsent && household.present != true && guest.present != true

    List pieces = []
    pieces << "people=${people.collect { "${it.name}:${it.score}" }.join(', ')}"
    pieces << "thirdParty=${household.score ?: 0}"
    pieces << "guest=${guest.score ?: 0}${gmActive ? ' active' : ' inactive'}"

    String bestEvidence = ""
    if (gmActive) bestEvidence = "Guest Mode"
    else if (presentPeople) bestEvidence = presentPeople.collect { "${it.name} ${it.score}" }.join(", ")
    else if (household.present) bestEvidence = "Third Party Services"

    return [
        occupied: occupied,
        allAbsent: allAbsent,
        confidence: confidence,
        people: people,
        household: household,
        guest: guest,
        guestModeActive: gmActive,
        hasConfiguredPresenceSources: (people || asList(houseEvidenceSwitches)) ? true : false,
        bestEvidence: bestEvidence,
        summary: pieces.join(" | ")
    ]
}

// Hub cost: in-memory reads of state.ipStatus, one per IP (each was a whole-state
// atomicState read before 5.3.0).
Map evaluatePerson(Map profile, Boolean manualSingleSweepIp = false) {
    String name = profile.name ?: "Person ${profile.index}"
    Integer score = 0
    List evidence = []
    List ignored = []

    List presenceDevices = profile.presenceDevices ?: []
    Boolean mobilePresent = false
    presenceDevices.each { dev ->
        Boolean stale = isEvidenceStale(dev, "presence")
        String value = safeCurrentValue(dev, "presence")
        if (value == "present" && !stale) {
            mobilePresent = true
            evidence << "${dev.displayName}=present"
        } else if (value == "present" && stale) {
            ignored << "${dev.displayName}=present stale"
        }
    }
    if (mobilePresent) score += weightMobile()

    Boolean ipReachable = false
    (profile.ips ?: []).each { String ip ->
        Map row = ((state.ipStatus ?: [:]) as Map)[ip] as Map
        if (manualSingleSweepIp == true) {
            // For the Manual Refresh data action, use the most recent full sweep
            // exactly as it completed. A failed sweep contributes no IP presence
            // evidence, even when the normal failure threshold would still carry
            // forward a prior success.
            if (row?.lastReachable == true) {
                ipReachable = true
                evidence << "${ip}=reachable (manual sweep)"
            } else if (row?.lastResult == "unreachable") {
                ignored << "${ip}=unreachable (manual sweep)"
            }
        } else if (ipIsReachableAndFresh(row)) {
            ipReachable = true
            evidence << "${ip}=reachable"
        } else if (row?.lastReachable == true) {
            ignored << "${ip}=reachable stale"
        }
    }
    // While a departure confirmation runs for this person (5.3.4), the phone app has said they left but the
    // network has not yet been asked; their IP evidence keeps counting as home until the confirmation ends.
    if (!ipReachable && profile.ips && departureConfirmActive(profile.index as Integer)) {
        ipReachable = true
        evidence << "${(profile.ips as List)[0]}=confirming departure"
    }
    if (ipReachable) score += weightIp()

    score = Math.min(100, score)
    Boolean present = score >= personThreshold()

    return [
        index: profile.index,
        name: name,
        presenceDevices: profile.presenceDevices ?: [],
        score: score,
        present: present,
        evidence: evidence,
        ignored: ignored,
        ips: profile.ips ?: []
    ]
}

Map evaluateHouseholdEvidence() {
    Integer score = 0
    List evidence = []
    List ignored = []
    List providers = []

    List switches = asList(houseEvidenceSwitches)
    Boolean anyOn = false

    switches.each { dev ->
        Boolean stale = isEvidenceStale(dev, "switch")
        String value = safeCurrentValue(dev, "switch") ?: "unknown"
        Boolean effectiveHome = (value == "on" && !stale)
        providers << [
            key: deviceHistoryKey(dev),
            name: dev?.displayName ?: "Third Party Provider",
            status: effectiveHome ? "Home" : "Departed"
        ]

        if (value == "on" && !stale) {
            anyOn = true
            evidence << "${dev.displayName}=on"
        } else if (value == "on" && stale) {
            ignored << "${dev.displayName}=on stale"
        }
    }

    if (anyOn) score += weightHouseSwitch()
    score = Math.min(100, score)

    return [
        score: score,
        present: score >= houseThreshold(),
        evidence: evidence,
        ignored: ignored,
        providers: providers
    ]
}

Map evaluateGuestEvidence() {
    Boolean mode = guestModeActive()
    Integer score = mode ? 100 : 0

    return [
        score: score,
        present: mode,
        active: mode,
        modeActive: mode
    ]
}

// Hub cost: in-memory state reads and writes only (was 12 atomicState round trips).
void scheduleOccupied(String reason, Integer confidence, String evidence) {
    Integer delay = arrivalDelayValue()
    if (delay <= 0) {
        state.pendingAction = ""
        state.pendingDueMs = 0L
        unschedule("setOccupiedScheduled")
        unschedule("pendingTransitionWatchdog")
        setOccupied(reason, confidence, evidence)
        return
    }

    String pending = (state.pendingAction ?: "").toString().toLowerCase()
    Long dueMs = pendingDueMsValue()
    if (pending == "occupied" && dueMs > now()) {
        ensurePendingTransitionScheduled("occupied already pending")
        logDebug("Occupied already scheduled since ${state.pendingSince}")
        return
    }
    if (pending == "occupied" && dueMs > 0L && dueMs <= now()) {
        processExpiredPendingActionIfDue("occupied already due")
        return
    }

    state.pendingAction = "occupied"
    state.pendingDueMs = now() + (delay * 1000L)
    state.pendingReason = reason
    state.pendingConfidence = confidence
    state.pendingEvidence = evidence
    state.pendingSince = timestamp()
    state.lastDecision = "Scheduling occupied in ${delay} seconds - ${reason}"
    addHistory("pending occupied", state.lastDecision)
    runIn(delay, "setOccupiedScheduled", [overwrite: true])
    runIn(delay + 5, "pendingTransitionWatchdog", [overwrite: true])
}

// Hub cost: in-memory state reads and writes only (was 12 atomicState round trips).
void scheduleEmpty(String reason, Integer confidence, String evidence) {
    Integer delay = departureDelaySecondsValue()
    if (delay <= 0) {
        state.pendingAction = ""
        state.pendingDueMs = 0L
        unschedule("setEmptyScheduled")
        unschedule("pendingTransitionWatchdog")
        setEmpty(reason, confidence, evidence)
        return
    }

    String pending = (state.pendingAction ?: "").toString().toLowerCase()
    Long dueMs = pendingDueMsValue()
    if (pending == "empty" && dueMs > now()) {
        ensurePendingTransitionScheduled("empty already pending")
        logDebug("Empty already scheduled since ${state.pendingSince}")
        return
    }
    if (pending == "empty" && dueMs > 0L && dueMs <= now()) {
        processExpiredPendingActionIfDue("empty already due")
        return
    }

    state.pendingAction = "empty"
    state.pendingDueMs = now() + (delay * 1000L)
    state.pendingReason = reason
    state.pendingConfidence = confidence
    state.pendingEvidence = evidence
    state.pendingSince = timestamp()
    state.lastDecision = "Scheduling empty in ${delay} seconds - ${reason}"
    addHistory("pending empty", state.lastDecision)
    runIn(delay, "setEmptyScheduled", [overwrite: true])
    runIn(delay + 5, "pendingTransitionWatchdog", [overwrite: true])
}

@SuppressWarnings("unused")
void setOccupiedScheduled() {
    setOccupied((state.pendingReason ?: "scheduled occupied").toString(), (state.pendingConfidence ?: 0) as Integer, (state.pendingEvidence ?: "").toString())
}

// Hub cost: one state load and one state write for the runIn execution (was 18
// atomicState round trips plus those of setEmpty()).
@SuppressWarnings("unused")
void setEmptyScheduled() {
    Map result = evaluateAllEvidence()
    if (result.occupied == true || result.guestModeActive == true) {
        state.pendingAction = ""
        state.pendingDueMs = 0L
        state.lastDecision = "Cancelled empty - presence returned before departure delay expired"
        addHistory("cancel empty", state.lastDecision)
        logInfo(state.lastDecision)
        return
    }

    if (result.hasConfiguredPresenceSources != true) {
        state.pendingAction = ""
        state.pendingDueMs = 0L
        state.currentOccupancy = "pending_config"
        state.currentConfidence = 0
        state.lastDecision = "Cancelled empty - pending user and 3rd party systems configuration"
        state.lastNotifiedOverallState = ""
        logInfo(state.lastDecision)
        return
    }

    if (result.allAbsent == true) {
        setEmpty((state.pendingReason ?: "scheduled empty").toString(), (result.confidence ?: 0) as Integer, (result.bestEvidence ?: "").toString())
    } else {
        state.pendingAction = ""
        state.pendingDueMs = 0L
        state.lastDecision = "Cancelled empty - not all evidence is absent"
        addHistory("cancel empty", state.lastDecision)
        logInfo(state.lastDecision)
    }
}

// Hub cost: in-memory state reads and writes only (was 12 atomicState round trips);
// device commands unchanged.
void setOccupied(String reason, Integer confidence = 100, String evidence = "", Boolean forceNotify = false) {
    state.pendingAction = ""
    state.pendingDueMs = 0L
    unschedule("setEmptyScheduled")
    unschedule("pendingTransitionWatchdog")

    def target = outputDevice()
    if (!target) {
        state.lastDecision = "Cannot set occupied - no application main status target configured"
        addHistory("error", state.lastDecision)
        logWarn(state.lastDecision)
        return
    }

    suppressOutputEcho("occupied")
    if (!commandOutputOccupied(target)) {
        logWarn("Could not mark main status target occupied. Device may not expose a supported command.")
    }

    setOutputReason(target, "Occupied: ${reason}")
    setOutputAttributes(target, "occupied", confidence, evidence, reason)

    String previousCommitted = committedOccupancyState()
    Boolean changed = previousCommitted != "occupied"
    state.currentOccupancy = "occupied"
    state.currentConfidence = confidence
    state.lastOverallCommittedState = "occupied"
    state.lastDecision = "Occupied - ${reason}"
    state.lastChanged = timestamp()

    if (changed) addHistory("home status", "Overall home status: Home")
    notifyOverallStatusChange("occupied", forceNotify, changed)
    logInfo(state.lastDecision)
}

// Hub cost: in-memory state reads and writes only (was 20 atomicState round trips);
// device commands unchanged.
void setEmpty(String reason, Integer confidence = 0, String evidence = "", Boolean forceNotify = false) {
    state.pendingAction = ""
    state.pendingDueMs = 0L
    unschedule("setOccupiedScheduled")
    unschedule("pendingTransitionWatchdog")

    if (shouldGuardEmptyCommit(reason, forceNotify)) {
        Map latest = evaluateAllEvidence()
        if (latest.hasConfiguredPresenceSources != true) {
            state.currentOccupancy = "pending_config"
            state.currentConfidence = 0
            state.lastDecision = "Blocked Away - pending user and 3rd party systems configuration"
            state.lastNotifiedOverallState = ""
            addHistory("home status", "Overall away blocked: pending user and 3rd party systems configuration")
            logInfo(state.lastDecision)
            return
        }
        if (latest.occupied == true || latest.guestModeActive == true || latest.allAbsent != true) {
            String evidenceText = (latest.bestEvidence ?: latest.summary ?: "presence still detected").toString()
            state.lastDecision = "Blocked Away - presence still detected: ${evidenceText}"
            state.lastChanged = timestamp()
            addHistory("home status", "Overall away blocked: ${evidenceText}")
            logInfo(state.lastDecision)
            return
        }
    }

    def target = outputDevice()
    if (!target) {
        state.lastDecision = "Cannot set empty - no application main status target configured"
        addHistory("error", state.lastDecision)
        logWarn(state.lastDecision)
        return
    }

    suppressOutputEcho("empty")
    if (!commandOutputEmpty(target)) {
        logWarn("Could not mark main status target empty. Device may not expose a supported command.")
    }

    setOutputReason(target, "Empty: ${reason}")
    setOutputAttributes(target, "empty", confidence, evidence, reason)

    String previousCommitted = committedOccupancyState()
    Boolean changed = previousCommitted != "empty"
    state.currentOccupancy = "empty"
    state.currentConfidence = confidence
    state.lastOverallCommittedState = "empty"
    state.lastDecision = "Empty - ${reason}"
    state.lastChanged = timestamp()

    if (changed) addHistory("home status", "Overall home status: Departed")
    notifyOverallStatusChange("empty", forceNotify, changed)
    logInfo(state.lastDecision)
}

Boolean shouldGuardEmptyCommit(String reason, Boolean forceNotify = false) {
    if (manualOverrideActive()) return false
    String r = (reason ?: "").toString().toLowerCase()
    if (r.contains("manual force away")) return false
    return true
}

// ---------------- Manual occupancy override ----------------

void forceOverrideHome() {
    state.manualOverride = "occupied"
    state.manualOverrideText = "Force Home active since ${timestamp()}"
    state.pendingAction = ""
    unschedule("setOccupiedScheduled")
    unschedule("setEmptyScheduled")
    addHistory("manual override", "Force Home override enabled")
    setOccupied("manual Force Home override", 100, "Manual Override", true)
}

void forceOverrideAway() {
    state.manualOverride = "empty"
    state.manualOverrideText = "Force Away active since ${timestamp()}"
    state.pendingAction = ""
    unschedule("setOccupiedScheduled")
    unschedule("setEmptyScheduled")
    addHistory("manual override", "Force Away override enabled")
    setEmpty("manual Force Away override", 0, "Manual Override", true)
}

void removeForceOverride() {
    if (!manualOverrideActive()) {
        state.lastDecision = "No manual force override to remove"
        addHistory("manual override", "Remove Force pressed - no active override")
        evaluateOccupancy("manual override removal requested")
        return
    }

    String previous = manualOverrideStatusText()
    state.manualOverride = ""
    state.manualOverrideText = ""
    state.pendingAction = ""
    unschedule("setOccupiedScheduled")
    unschedule("setEmptyScheduled")
    addHistory("manual override", "Force override removed - ${previous}")
    evaluateOccupancy("manual force override removed")
}

Boolean manualOverrideActive() {
    return ["occupied", "empty"].contains(manualOverrideValue())
}

String manualOverrideValue() {
    return (state.manualOverride ?: "").toString().toLowerCase()
}

String manualOverrideStatusText() {
    String value = manualOverrideValue()
    if (value == "occupied") return "Force Home override active"
    if (value == "empty") return "Force Away override active"
    return "none"
}

// ---------------- Guest Mode ----------------

void startGuestMode() {
    if (masterPresenceStatusConfigured()) createOrUpdateGuestModeChildSwitch()
    Integer hours = guestModeDurationHoursValue()
    state.guestModeUntil = now() + (hours * 60L * 60L * 1000L)
    state.guestModeUntilText = formatEpochMs((state.guestModeUntil ?: 0L) as Long)

    def gm = guestModeSwitchDevice()
    suppressGuestSwitchEcho("on")
    try { gm?.on() } catch (Throwable ignored) { }

    Integer seconds = Math.max(1, hours * 60 * 60)
    runIn(seconds, "expireGuestMode", [overwrite: true])

    addHistory("guest mode", "Guest Mode started until ${state.guestModeUntilText}")
    notifyAll(guestModeOnNotificationText())
    evaluateOccupancy("Guest Mode started")
}

void cancelGuestMode() {
    if (masterPresenceStatusConfigured()) createOrUpdateGuestModeChildSwitch()
    state.guestModeUntil = 0L
    state.guestModeUntilText = ""
    unschedule("expireGuestMode")

    def gm = guestModeSwitchDevice()
    suppressGuestSwitchEcho("off")
    try { gm?.off() } catch (Throwable ignored) { }

    addHistory("guest mode", "Guest Mode ended manually")
    notifyAll("Guest Mode Off")
    evaluateOccupancy("Guest Mode cancelled")
}

@SuppressWarnings("unused")
void expireGuestMode() {
    state.guestModeUntil = 0L
    state.guestModeUntilText = ""

    def gm = guestModeSwitchDevice()
    suppressGuestSwitchEcho("off")
    try { gm?.off() } catch (Throwable ignored) { }

    addHistory("guest mode", "Guest Mode ended - timer expired")
    notifyAll("Guest Mode Off")
    evaluateOccupancy("Guest Mode expired")
}

Boolean guestModeActive() {
    Long until = (state.guestModeUntil ?: 0L) as Long
    Boolean timerActive = until && until > now()
    def gm = existingGuestModeSwitchDevice()
    Boolean switchActive = gm && safeCurrentValue(gm, "switch") == "on"
    return timerActive || switchActive
}

// ---------------- Output child ----------------

void createOrUpdateOutputChild() {
    if ((outputMode ?: "child") != "child") return

    String dni = childDni()
    String label = configuredChildName()
    def child = getChildDevice(dni)

    if (!child) {
        try {
            child = addChildDevice(
                "Hubitat Integrations",
                "Presence Manager Output",
                dni,
                [
                    label: label,
                    name: "Presence Manager Output",
                    isComponent: false
                ]
            )
            logInfo("Created application main child switch: ${label}")
        } catch (com.hubitat.app.exception.UnknownDeviceTypeException e) {
            logWarn("Driver 'Presence Manager Output' is not installed. Install the driver first, then reopen this app.")
            return
        } catch (Throwable t) {
            logWarn("Could not create application main child switch: ${safeMessage(t.message)}")
            return
        }
    } else {
        try { child.setLabel(label) } catch (Throwable ignored) { }
    }
}

Boolean masterPresenceStatusConfigured() {
    String mode = (outputMode ?: "child").toString()
    if (mode == "existing") return outputSwitch != null
    if (mode == "presence") return outputPresenceDevice != null

    try {
        return getChildDevice(childDni()) != null
    } catch (Throwable ignored) {
        return false
    }
}

def outputDevice() {
    String mode = (outputMode ?: "child").toString()
    if (mode == "existing") return outputSwitch
    if (mode == "presence") return outputPresenceDevice
    try {
        return getChildDevice(childDni())
    } catch (Throwable ignored) {
        return null
    }
}

String childDni() {
    return "presence-manager-output"
}

String configuredChildName() {
    String value = (childDeviceName ?: "Presence Manager Main Status").toString().trim()
    return value ?: "Presence Manager Main Status"
}

Boolean commandOutputOccupied(target) {
    return tryOutputCommands(target, ["on", "markPresent", "arrived", "present", "arrive"])
}

Boolean commandOutputEmpty(target) {
    return tryOutputCommands(target, ["off", "markAway", "departed", "notPresent", "depart"])
}

Boolean tryOutputCommands(target, List<String> commandNames) {
    if (!target) return false

    List<String> attempted = []
    for (String commandName : (commandNames ?: [])) {
        attempted << commandName
        try {
            target."${commandName}"()
            logDebug("Output command succeeded: ${target.displayName}.${commandName}()")
            return true
        } catch (MissingMethodException ignored) {
            // Try next conventional command.
        } catch (Throwable t) {
            logDebug("Output command failed: ${target.displayName}.${commandName}() - ${safeMessage(t.message)}")
        }
    }

    logWarn("No usable output command found on ${target?.displayName}. Tried: ${attempted.join(', ')}")
    return false
}

void setOutputReason(target, String reason) {
    try { target.setReason(reason) } catch (Throwable ignored) { }
}

void setOutputAttributes(target, String occupancyValue, Integer confidence, String evidence, String reason) {
    try { target.setPresenceManagerState(occupancyValue, confidence, evidence, reason, guestModeActive()) } catch (Throwable ignored) { }
}

// ---------------- Per-person presence devices ----------------
// One child presence device per user, labelled with the user's name and set from
// Presence Manager's own reported status for that user (Home at once, Departed
// after the departure-report hold). These devices are outputs only: they are
// never read back as evidence, so the app's decision can't feed itself. The
// phone's own presence device is never written to.

String personOutputDniPrefix() { return "presence-manager-person-" }

// Keyed by name, not by slot number, because deleting a user shifts the slots up
// and a slot-keyed device would silently start reporting a different person.
// Renaming a user therefore replaces that user's device.
String personOutputDni(String name) {
    String slug = (name ?: "").toString().toLowerCase().replaceAll(/[^a-z0-9]+/, "-").replaceAll(/^-+|-+$/, "")
    return personOutputDniPrefix() + (slug ?: "user")
}

void syncPersonOutputDevices() {
    try {
        Map snapshot = (state.personStatusSnapshot ?: [:]) as Map
        String prefix = personOutputDniPrefix()
        Map existing = [:]
        (getChildDevices() ?: []).each { d ->
            String dni = d?.deviceNetworkId?.toString() ?: ""
            if (dni.startsWith(prefix)) existing[dni] = d
        }

        Set<String> wanted = [] as Set
        personProfiles().each { Map p ->
            String name = (p.name ?: "").toString()
            String dni = personOutputDni(name)
            if (wanted.contains(dni)) dni = "${dni}-${p.index}"
            wanted << dni

            def child = existing[dni]
            if (!child) {
                try {
                    child = addChildDevice("Hubitat Integrations", "Presence Manager Output", dni,
                        [label: name, name: name, isComponent: false])
                    logInfo("Created presence device for ${name}")
                } catch (Throwable t) {
                    logWarn("Could not create presence device for ${name}: ${safeMessage(t.message)}")
                    return
                }
            } else {
                // Both the device name and the label carry the user's name.
                if (child.label != name) { try { child.setLabel(name) } catch (Throwable ignored) { } }
                if (child.name != name) { try { child.setName(name) } catch (Throwable ignored) { } }
            }

            Map row = (snapshot["person${p.index}"] instanceof Map) ? (snapshot["person${p.index}"] as Map) : [:]
            String status = (row.reportedStatus ?: row.status ?: "").toString()
            if (!status) return
            Boolean home = status == "Home"
            Integer score = 0
            try { score = (row.score ?: 0) as Integer } catch (Throwable ignored) { score = 0 }

            String wantPresence = home ? "present" : "not present"
            String havePresence = safeCurrentValue(child, "presence")
            // Not safeCurrentValue: its ?: turns a confidence of 0 into "", which would
            // never match and would resend the state on every evaluation.
            def confidenceNow = null
            try { confidenceNow = child.currentValue("confidence") } catch (Throwable ignored) { }
            String haveConfidence = confidenceNow == null ? "" : confidenceNow.toString()
            if (havePresence == wantPresence && haveConfidence == score.toString()) return

            String reason = home ? "Presence Manager: ${name} is Home" : "Presence Manager: ${name} has departed"
            try {
                child.setPresenceManagerState(home ? "occupied" : "empty", score, "Presence Manager user status", reason, false)
            } catch (Throwable t) {
                logWarn("Could not update presence device for ${name}: ${safeMessage(t.message)}")
            }
        }

        existing.each { String dni, d ->
            if (wanted.contains(dni)) return
            try {
                deleteChildDevice(dni)
                logInfo("Removed presence device ${d?.displayName} (user no longer configured)")
            } catch (Throwable t) {
                logWarn("Could not remove presence device ${d?.displayName}: ${safeMessage(t.message)}")
            }
        }
    } catch (Throwable t) {
        logWarn("Per-person presence device sync failed: ${safeMessage(t.message)}")
    }
}

// ---------------- Guest Mode child switch ----------------

void createOrUpdateGuestModeChildSwitch() {
    if (!masterPresenceStatusConfigured()) return

    String dni = guestModeChildDni()
    String label = configuredGuestModeChildName()
    def child = getChildDevice(dni)

    if (!child) {
        try {
            child = addChildDevice(
                "Hubitat Integrations",
                "Presence Manager Guest Mode Switch",
                dni,
                [
                    label: label,
                    name: "Presence Manager Guest Mode Switch",
                    isComponent: false
                ]
            )
            logInfo("Created Guest Mode child switch: ${label}")
        } catch (com.hubitat.app.exception.UnknownDeviceTypeException e) {
            logWarn("Driver 'Presence Manager Guest Mode Switch' is not installed. Install the driver first, then reopen this app.")
            return
        } catch (Throwable t) {
            logWarn("Could not create Guest Mode child switch: ${safeMessage(t.message)}")
            return
        }
    } else {
        try { child.setLabel(label) } catch (Throwable ignored) { }
    }
}

def existingGuestModeSwitchDevice() {
    try {
        return getChildDevice(guestModeChildDni())
    } catch (Throwable ignored) {
        return null
    }
}

def guestModeSwitchDevice() {
    createOrUpdateGuestModeChildSwitch()
    return existingGuestModeSwitchDevice()
}

String guestModeChildDni() {
    return "presence-manager-guest-mode"
}

String guestSwitchCreatedHtml() {
    def gm = existingGuestModeSwitchDevice()
    if (gm) return "<span style='color:green;font-weight:bold;'>Guest Mode child switch: ${html(gm.displayName ?: configuredGuestModeChildName())}.</span>"
    if (state.masterSetupPending) return "<span style='color:#777;font-weight:bold;'>Guest Mode child switch creation/update is queued.</span>"
    return "<span style='color:#777;'>Guest Mode child switch will be created automatically after the main status target is ready.</span>"
}

String configuredGuestModeChildName() {
    String base = configuredMasterPresenceStatusNameForGuestMode()
    if (!base) base = "Presence Manager Main Status"
    if (base.toLowerCase().endsWith("guest mode")) return base
    return "${base} Guest Mode"
}

String configuredMasterPresenceStatusNameForGuestMode() {
    String mode = (outputMode ?: "child").toString()
    if (mode == "existing" && outputSwitch) return outputSwitch.displayName?.toString()?.trim()
    if (mode == "presence" && outputPresenceDevice) return outputPresenceDevice.displayName?.toString()?.trim()
    return configuredChildName()
}

// ---------------- People and input collection ----------------

Integer maxPeople() { return 10 }

String personSaveButtonLabel(Integer index) {
    return "Save Person ${index}"
}

Integer personSaveIndexFromButton(String btn) {
    try {
        String suffix = (btn ?: "").replace("savePersonBtn", "")
        Integer value = suffix as Integer
        Integer count = personCountValue()
        if (value < 1 || value > count) return null
        if (personCreatedValue(value) && !personEditingValue(value)) return null
        return value
    } catch (Throwable ignored) {
        return null
    }
}

void schedulePersonIpTest(Integer index) {
    if (!index || index < 1 || index > personCountValue()) return
    if (!primaryVisibleIpForPerson(index) && !primaryConfiguredIpForPerson(index)) return

    state.pendingPersonIpTestIndex = index
    state.lastPingScheduled = "Automatic IP test for Person ${index} scheduled"
    runIn(2, "runPendingPersonIpTest", [overwrite: true])
}

@SuppressWarnings("unused")
void runPendingPersonIpTest() {
    Integer index = null
    try { index = (state.pendingPersonIpTestIndex ?: 0) as Integer } catch (Throwable ignored) { index = 0 }
    state.pendingPersonIpTestIndex = 0

    if (!index || index < 1 || index > personCountValue()) return
    testPersonIp(index)
}

void testPersonIp(Integer index) {
    if (!index || index < 1 || index > personCountValue()) return

    String ip = primaryConfiguredIpForPerson(index) ?: primaryVisibleIpForPerson(index)
    if (!ip) {
        addHistory("ip", "Automatic IP test ignored - Person ${index} has no valid accepted IP")
        return
    }

    Map status = (state.ipStatus ?: [:]) as Map
    Map current = (status[ip] ?: [:]) as Map
    state.lastPingStarted = timestamp()
    Map row = pingIpAddress(ip, current)
    status[ip] = row
    state.ipStatus = status
    state.lastPingScheduled = "Automatic IP test completed"
    addHistory("ip", "Automatically tested Person ${index} IP ${ip}: ${row.lastResult}")
    evaluateOccupancy("automatic IP test for Person ${index}")
}

String primaryConfiguredIpForPerson(Integer index) {
    List<String> ips = configuredIpsForPerson(index)
    return ips ? ips[0] : ""
}

Integer currentDraftPersonIndex() {
    Integer count = personCountValue()
    for (int i = 1; i <= count; i++) {
        if (!personCreatedValue(i)) return i
    }
    return null
}

String personDisplayNameForIndex(Integer index) {
    String name = (settings["personName${index}"] ?: "Person ${index}").toString().trim()
    return name ?: "Person ${index}"
}

void savePerson(Integer index) {
    if (!index || index < 1 || index > personCountValue()) return
    if (!personHasAnyVisibleConfiguration(index)) {
        logDebug("Save Person ignored - Person ${index} has no captured details")
        return
    }

    if (!visiblePresenceDeviceSelectionValid(index)) {
        logDebug("Save Person ignored - Person ${index} selected device does not expose presence")
        return
    }

    Boolean wasCreated = personCreatedValue(index)
    Boolean wasEditing = personEditingValue(index)

    if (wasEditing) {
        copyVisibleEditSettingsToSavedPerson(index)
        clearEditPersonSettings(index)
        setPersonEditing(index, false)
    }

    setPersonCreated(index, true)
    String name = personDisplayNameForIndex(index)
    String historyMessage = wasCreated ? "User edited: ${name}" : "User created: ${name}"
    addHistory("person", historyMessage)
    logInfo(historyMessage)
    evaluateOccupancy("User ${name} saved")
}

void addAnotherPerson() {
    Integer count = personCountValue()
    if (count >= maxPeople()) {
        addHistory("person", "Add another user ignored - maximum ${maxPeople()} reached")
        return
    }

    if (!allVisiblePeopleCreated()) {
        addHistory("person", "Add another user ignored - current person has not been saved")
        return
    }

    Integer newCount = count + 1
    clearPersonSettings(newCount)
    setPersonCreated(newCount, false)
    app.updateSetting("personCount", [type: "enum", value: newCount.toString()])
    addHistory("person", "Opened Person ${newCount} for configuration")
}


Integer personEditIndexFromButton(String btn) {
    try {
        String suffix = (btn ?: "").replace("editPersonBtn", "")
        Integer value = suffix as Integer
        Integer count = personCountValue()
        if (value < 1 || value > count || !personCreatedValue(value)) return null
        return value
    } catch (Throwable ignored) {
        return null
    }
}

Integer personCancelEditIndexFromButton(String btn) {
    try {
        String suffix = (btn ?: "").replace("cancelEditPersonBtn", "")
        Integer value = suffix as Integer
        Integer count = personCountValue()
        if (value < 1 || value > count || !personCreatedValue(value)) return null
        return value
    } catch (Throwable ignored) {
        return null
    }
}

void editPerson(Integer index) {
    if (!index || index < 1 || index > personCountValue() || !personCreatedValue(index)) return
    copySavedPersonToEditSettings(index)
    setPersonEditing(index, true)
}

void cancelEditPerson(Integer index) {
    if (!index || index < 1 || index > personCountValue() || !personCreatedValue(index)) return
    clearEditPersonSettings(index)
    setPersonEditing(index, false)
}

Integer personIndexFromButton(String btn) {
    try {
        String suffix = (btn ?: "").replace("deletePersonBtn", "")
        Integer value = suffix as Integer
        Integer count = personCountValue()
        if (value < 2 || value > count || !personCreatedValue(value)) return null
        return value
    } catch (Throwable ignored) {
        return null
    }
}

void deletePerson(Integer index) {
    Integer count = personCountValue()
    if (!index || count <= 1 || index < 2 || index > count || !personCreatedValue(index)) return

    String deletedName = personDisplayNameForIndex(index)

    for (int i = index; i < count; i++) {
        copyPersonSettings(i + 1, i)
    }
    shiftPersonStatusSnapshotOnDelete(index, count)

    clearPersonSettings(count)
    app.updateSetting("personCount", [type: "enum", value: (count - 1).toString()])
    addHistory("person", "User deleted: ${deletedName}")
    logInfo("User deleted: ${deletedName}")
    evaluateOccupancy("User ${deletedName} deleted")
}

void copyPersonSettings(Integer fromIndex, Integer toIndex) {
    app.updateSetting("personName${toIndex}", [type: "text", value: (settings["personName${fromIndex}"] ?: "").toString()])
    app.updateSetting("ipAddressText${toIndex}", [type: "text", value: (settings["ipAddressText${fromIndex}"] ?: "").toString()])
    setPersonCreated(toIndex, personCreatedValue(fromIndex))
    setPersonEditing(toIndex, false)

    def dev = settings["presenceDevices${fromIndex}"]
    if (dev) {
        String idValue = ""
        try { idValue = dev.id?.toString() ?: "" } catch (Throwable ignored) { idValue = "" }
        if (idValue) app.updateSetting("presenceDevices${toIndex}", [type: "capability.presenceSensor", value: idValue])
        else clearPresenceDeviceSetting(toIndex)
    } else {
        clearPresenceDeviceSetting(toIndex)
    }

    clearEditPersonSettings(toIndex)
}

// Keep state.personStatusSnapshot (keyed by "person<index>") aligned with the
// same index shift copyPersonSettings() performs above. Without this, the person that
// slides into a deleted slot inherits the deleted/shifted predecessor's stale
// reportedStatus / candidateStatus, causing the Activity Report to log a phantom
// Home/Departed transition for the wrong person on the next evaluation.
void shiftPersonStatusSnapshotOnDelete(Integer deletedIndex, Integer countBeforeDelete) {
    Map snapshot = (state.personStatusSnapshot ?: [:]) as Map
    for (int i = deletedIndex; i < countBeforeDelete; i++) {
        String fromKey = "person${i + 1}"
        String toKey = "person${i}"
        if (snapshot.containsKey(fromKey)) snapshot[toKey] = snapshot[fromKey]
        else snapshot.remove(toKey)
    }
    snapshot.remove("person${countBeforeDelete}")
    state.personStatusSnapshot = snapshot
}

void clearPersonSettings(Integer index) {
    app.updateSetting("personName${index}", [type: "text", value: ""])
    app.updateSetting("ipAddressText${index}", [type: "text", value: ""])
    clearPresenceDeviceSetting(index)
    clearEditPersonSettings(index)
    setPersonCreated(index, false)
    setPersonEditing(index, false)
}

void clearPresenceDeviceSetting(Integer index) {
    try {
        app.removeSetting("presenceDevices${index}")
    } catch (Throwable ignored) {
        try { app.updateSetting("presenceDevices${index}", [type: "capability.presenceSensor", value: null]) } catch (Throwable ignored2) { }
    }
}

void initialisePersonCreationState() {
    if (state.personCreationModelInitialised == true) return

    Integer count = personCountValue()
    Map existingMap = (state.personCreatedMap ?: [:]) as Map
    Map createdMap = [:]

    for (int i = 1; i <= count; i++) {
        Object existing = existingMap[i.toString()]
        Boolean created = false
        if (existing instanceof Boolean) created = existing
        else if (existing != null) created = existing.toString().equalsIgnoreCase("true")
        else if (i > 1) created = true
        else created = personHasAnyConfiguration(i)
        createdMap[i.toString()] = created
    }

    state.personCreatedMap = createdMap
    state.personCreationModelInitialised = true
}

Boolean personHasAnyConfiguration(Integer index) {
    if ((settings["personName${index}"] ?: "").toString().trim()) return true
    if ((settings["ipAddressText${index}"] ?: "").toString().trim()) return true
    if (settings["presenceDevices${index}"]) return true
    return false
}

Boolean personCreatedValue(Integer index) {
    Map createdMap = (state.personCreatedMap ?: [:]) as Map
    Object value = createdMap[index?.toString()]
    if (value instanceof Boolean) return value
    if (value == null) return false
    return value.toString().equalsIgnoreCase("true")
}

void setPersonCreated(Integer index, Boolean created) {
    if (!index) return
    Map createdMap = (state.personCreatedMap ?: [:]) as Map
    createdMap[index.toString()] = created == true
    state.personCreatedMap = createdMap
}


void initialisePersonEditingState() {
    Integer count = personCountValue()
    Map editingMap = (state.personEditingMap ?: [:]) as Map
    Boolean changed = false
    for (int i = 1; i <= count; i++) {
        String key = i.toString()
        if (!editingMap.containsKey(key)) {
            editingMap[key] = false
            changed = true
        }
    }
    if (changed || state.personEditingMap == null) {
        state.personEditingMap = editingMap
    }
}

Boolean personEditingValue(Integer index) {
    Map editingMap = (state.personEditingMap ?: [:]) as Map
    Object value = editingMap[index?.toString()]
    if (value instanceof Boolean) return value
    if (value == null) return false
    return value.toString().equalsIgnoreCase("true")
}

void setPersonEditing(Integer index, Boolean editing) {
    if (!index) return
    Map editingMap = (state.personEditingMap ?: [:]) as Map
    editingMap[index.toString()] = editing == true
    state.personEditingMap = editingMap
}

String personNameInputKey(Integer index) { return personEditingValue(index) ? "editPersonName${index}" : "personName${index}" }
String personPresenceInputKey(Integer index) { return personEditingValue(index) ? "editPresenceDevices${index}" : "presenceDevices${index}" }
String personIpInputKey(Integer index) { return personEditingValue(index) ? "editIpAddressText${index}" : "ipAddressText${index}" }

Boolean personHasAnyVisibleConfiguration(Integer index) {
    if ((settings[personNameInputKey(index)] ?: "").toString().trim()) return true
    if ((settings[personIpInputKey(index)] ?: "").toString().trim()) return true
    if (settings[personPresenceInputKey(index)]) return true
    return false
}

String primaryVisibleIpForPerson(Integer index) {
    List<String> ips = validatedIpsFromText((settings[personIpInputKey(index)] ?: "").toString()).accepted
    return ips ? ips[0] : ""
}

void copySavedPersonToEditSettings(Integer index) {
    app.updateSetting("editPersonName${index}", [type: "text", value: (settings["personName${index}"] ?: "").toString()])
    app.updateSetting("editIpAddressText${index}", [type: "text", value: (settings["ipAddressText${index}"] ?: "").toString()])

    def dev = settings["presenceDevices${index}"]
    if (dev) {
        String idValue = ""
        try { idValue = dev.id?.toString() ?: "" } catch (Throwable ignored) { idValue = "" }
        if (idValue) app.updateSetting("editPresenceDevices${index}", [type: "capability.presenceSensor", value: idValue])
        else clearEditPresenceDeviceSetting(index)
    } else {
        clearEditPresenceDeviceSetting(index)
    }
}

void copyVisibleEditSettingsToSavedPerson(Integer index) {
    app.updateSetting("personName${index}", [type: "text", value: (settings["editPersonName${index}"] ?: "").toString()])
    app.updateSetting("ipAddressText${index}", [type: "text", value: (settings["editIpAddressText${index}"] ?: "").toString()])

    def dev = settings["editPresenceDevices${index}"]
    if (dev) {
        String idValue = ""
        try { idValue = dev.id?.toString() ?: "" } catch (Throwable ignored) { idValue = "" }
        if (idValue) app.updateSetting("presenceDevices${index}", [type: "capability.presenceSensor", value: idValue])
        else clearPresenceDeviceSetting(index)
    } else {
        clearPresenceDeviceSetting(index)
    }
}

void clearEditPersonSettings(Integer index) {
    app.updateSetting("editPersonName${index}", [type: "text", value: ""])
    app.updateSetting("editIpAddressText${index}", [type: "text", value: ""])
    clearEditPresenceDeviceSetting(index)
}

void clearEditPresenceDeviceSetting(Integer index) {
    try {
        app.removeSetting("editPresenceDevices${index}")
    } catch (Throwable ignored) {
        try { app.updateSetting("editPresenceDevices${index}", [type: "capability.presenceSensor", value: null]) } catch (Throwable ignored2) { }
    }
}

String personSavedSummaryHtml(Integer index) {
    String name = (settings["personName${index}"] ?: "Person ${index}").toString().trim()
    if (!name) name = "Person ${index}"
    def dev = settings["presenceDevices${index}"]
    Boolean devValid = dev ? deviceHasPresenceAttribute(dev) : false
    String devName = dev ? (dev.displayName ?: "selected") : "none configured"
    String presenceValue = devValid ? (safeCurrentValue(dev, "presence") ?: "unknown") : ""
    String ip = primaryConfiguredIpForPerson(index)
    String ipStatus = ip ? ipStatusSummaryHtml(ip, ((state.ipStatus ?: [:]) as Map)[ip] as Map) : "none configured"

    String out = "<div class='pm-table-wrap'><table class='pm-kv-table'>"
    out += rowHtml("Name", name)
    out += rowHtmlRawValue("Geolocation device", dev ? (devValid ? "${html(devName)} = ${presenceStatusHtml(presenceValue)}" : "${html(devName)} - <span style='color:red;font-weight:bold;'>invalid presence device</span>") : html(devName))
    out += rowHtml("Configured IP", ip ?: "none configured")
    out += rowHtmlRawValue("IP status", ipStatus)
    out += "</table></div>"
    return out
}

Boolean anyPersonEditing() {
    Integer count = personCountValue()
    for (int i = 1; i <= count; i++) {
        if (personEditingValue(i)) return true
    }
    return false
}

Boolean peopleReadyForAdd() {
    return allVisiblePeopleCreated() && !anyPersonEditing()
}

Boolean allVisiblePeopleCreated() {
    Integer count = personCountValue()
    for (int i = 1; i <= count; i++) {
        if (!personCreatedValue(i)) return false
    }
    return true
}

List<Map> personProfiles() {
    List<Map> people = []
    Integer count = personCountValue()

    for (int i = 1; i <= count; i++) {
        if (!personCreatedValue(i)) continue
        String name = (settings["personName${i}"] ?: "Person ${i}").toString().trim()
        if (!name) name = "Person ${i}"

        List validPresenceDevices = asList(settings["presenceDevices${i}"]).findAll { dev -> deviceHasPresenceAttribute(dev) }

        people << [
            index: i,
            name: name,
            presenceDevices: validPresenceDevices,
            ips: configuredIpsForPerson(i)
        ]
    }

    return people
}

List allPresenceDevices() {
    List devices = []
    personProfiles().each { Map p -> devices.addAll(p.presenceDevices ?: []) }
    return uniqueDevices(devices)
}

List allEvidenceSwitches() {
    List devices = []
    devices.addAll(asList(houseEvidenceSwitches))
    return uniqueDevices(devices)
}

List uniqueDevices(List devices) {
    Map byId = [:]
    (devices ?: []).each { dev ->
        if (dev) byId[dev.id?.toString() ?: dev.displayName] = dev
    }
    return byId.values() as List
}

List asList(value) {
    if (!value) return []
    if (value instanceof List) return value
    return [value]
}

List<String> configuredIpsForPerson(Integer index) {
    String raw = (settings["ipAddressText${index}"] ?: "").toString()
    return validatedIpsFromText(raw).accepted
}

List<String> allConfiguredIps() {
    List<String> ips = []
    personProfiles().each { Map p -> ips.addAll(p.ips ?: []) }
    return ips.unique()
}

Map validatedIpsFromText(String raw) {
    List<String> tokens = (raw ?: "").split(/[\n,; ]+/).collect { it.trim() }.findAll { it }
    List<String> accepted = []
    List<String> invalid = []
    List<String> nonLocal = []
    List<String> duplicate = []
    List<String> extra = []
    Set<String> seenValid = new LinkedHashSet<String>()

    tokens.each { String ip ->
        if (!isValidIpv4(ip)) {
            invalid << ip
        } else if (seenValid.contains(ip)) {
            duplicate << ip
        } else if (localSubnetRequired() && !isLocalSlash24(ip)) {
            seenValid << ip
            nonLocal << ip
        } else if (accepted.size() >= 1) {
            seenValid << ip
            extra << ip
        } else {
            seenValid << ip
            accepted << ip
        }
    }

    return [accepted: accepted, invalid: invalid, nonLocal: nonLocal, duplicate: duplicate, extra: extra]
}

String personIpValidationHtml(Integer index) {
    Map v = validatedIpsFromText((settings[personIpInputKey(index)] ?: "").toString())
    if (!v.accepted && !v.invalid && !v.nonLocal && !v.duplicate && !v.extra) return ""

    String acceptedIp = ((v.accepted ?: []) ? (v.accepted[0] ?: "").toString() : "")

    String out = "<div style='font-size:0.9em'>"
    out += "<b>IP validation for person ${index}</b><br/>"
    out += "Accepted phone IP: ${html(acceptedIp ?: 'none')}<br/>"
    if (acceptedIp) out += "Last reachability check: ${personIpReachabilityHtml(acceptedIp)}<br/>"
    if (v.extra) out += "Extra IP ignored because only one IP is allowed per person: ${html(v.extra.join(', '))}<br/>"
    if (v.invalid) out += "Invalid: ${html(v.invalid.join(', '))}<br/>"
    if (v.nonLocal) out += "Non-local /24 ignored: ${html(v.nonLocal.join(', '))}<br/>"
    if (v.duplicate) out += "Duplicate ignored: ${html(v.duplicate.join(', '))}<br/>"
    out += "</div>"
    return out
}

String personIpReachabilityHtml(String ip) {
    Map status = (state.ipStatus ?: [:]) as Map
    Map row = (status[ip] ?: [:]) as Map
    if (!row?.lastChecked) return "not checked yet"

    String result = (row.lastResult ?: "unknown").toString()
    String checked = row.lastChecked ? " at ${html(row.lastChecked.toString())}" : ""
    String error = row.error ? " (${html(row.error.toString())})" : ""
    if (row.lastReachable == true) return "<span style='color:green;font-weight:bold;'>reachable</span>${checked}"
    return "<span style='color:red;font-weight:bold;'>unreachable</span>${checked}${error}"
}

String personPresenceValidationHtml(Integer index) {
    def dev = settings[personPresenceInputKey(index)]
    if (!dev) return ""
    if (deviceHasPresenceAttribute(dev)) return "<span style='color:green;font-weight:bold;'>Presence attribute detected.</span>"
    return "<span style='color:red;font-weight:bold;'>Selected device does not expose a live presence attribute. Choose the Hubitat mobile app geolocation presence sensor.</span>"
}

Boolean visiblePresenceDeviceSelectionValid(Integer index) {
    def dev = settings[personPresenceInputKey(index)]
    if (!dev) return true
    return deviceHasPresenceAttribute(dev)
}

Boolean deviceHasPresenceAttribute(dev) {
    if (!dev) return false
    try { if (dev.hasAttribute("presence")) return true } catch (Throwable ignored) { }
    try {
        def attrs = dev.supportedAttributes
        if (attrs && attrs.any { a -> (a?.name ?: a?.toString())?.toString() == "presence" }) return true
    } catch (Throwable ignored) { }
    try {
        String value = dev.currentValue("presence")?.toString()
        if (value) return true
    } catch (Throwable ignored) { }
    return false
}

Boolean localSubnetRequired() {
    if (requireLocalIpSubnet == null) return true
    try { return requireLocalIpSubnet as Boolean } catch (Throwable ignored) { return true }
}

Boolean isValidIpv4(String ip) {
    if (!(ip ==~ /^\d{1,3}(\.\d{1,3}){3}$/)) return false
    List<Integer> parts = ip.split(/\./).collect { it as Integer }
    if (parts.any { it < 0 || it > 255 }) return false
    if (parts[0] == 0 || parts[0] == 127 || parts[0] >= 224) return false
    if (parts[3] == 0 || parts[3] == 255) return false
    return true
}

Boolean isLocalSlash24(String ip) {
    String hubIp = hubIpAddress()
    if (!hubIp || !isValidIpv4(hubIp)) return true
    List a = ip.split(/\./) as List
    List b = hubIp.split(/\./) as List
    return a[0] == b[0] && a[1] == b[1] && a[2] == b[2]
}

String hubIpAddress() {
    try {
        def hub = location?.hubs ? location.hubs[0] : null
        return (hub?.localIP ?: hub?.localIp ?: "").toString()
    } catch (Throwable ignored) {
        return ""
    }
}

// ---------------- Evidence freshness ----------------

void seedEvidenceTime(dev, String attr) {
    if (!dev || !attr) return
    String value = safeCurrentValue(dev, attr)
    if ((attr == "presence" && value == "present") || (attr == "switch" && value == "on")) {
        updateEvidenceTime(dev, attr)
    }
}

// Hub cost: in-memory update of state.evidenceTimes (was a whole-state read and write).
void updateEvidenceTime(dev, String attr) {
    if (!dev || !attr) return
    Map times = (state.evidenceTimes ?: [:]) as Map
    times[evidenceKey(dev, attr)] = now()
    state.evidenceTimes = times
}

// Hub cost: in-memory read of state.evidenceTimes. Called per device per evaluation;
// before 5.3.0 each call was a whole-state atomicState read.
Boolean isEvidenceStale(dev, String attr) {
    Long cutoffMs = staleEvidenceHoursValue() * 60L * 60L * 1000L
    if (cutoffMs <= 0L) return false
    Map times = (state.evidenceTimes ?: [:]) as Map
    Long lastMs = (times[evidenceKey(dev, attr)] ?: 0L) as Long
    if (!lastMs) return false
    return (now() - lastMs) > cutoffMs
}

String evidenceKey(dev, String attr) {
    return "${dev?.id ?: dev?.displayName}:${attr}"
}

Boolean ipIsReachableAndFresh(Map row) {
    if (!row) return false
    Integer failures = (row.failureCount ?: 0) as Integer
    Long checkedMs = (row.lastCheckedMs ?: 0L) as Long
    Long successMs = (row.lastSuccessMs ?: 0L) as Long
    Long freshnessMs = Math.max(60000L, pingIntervalValue() * 2500L)

    if (row.lastReachable == true && checkedMs && (now() - checkedMs) <= freshnessMs) return true
    if (successMs && failures > 0 && failures < ipFailureThresholdValue()) return true
    return false
}

// ---------------- Approximate address (OpenStreetMap Nominatim) ----------------
// Backlogged feature. Only ever runs when the "Look up address now" button is
// clicked - never automatically - since it sends the hub's home coordinates to an
// external third-party service. This is the app's first outbound HTTP call of any
// kind; the async response object below (hasError/getErrorMessage/getJson) is
// Hubitat's own wrapper and can't be exercised outside the real hub, so this needs
// an actual on-hub test before being trusted, not just a clean local compile.

void lookupApproximateAddress() {
    Double lat = null
    Double lon = null
    try { lat = location?.latitude as Double } catch (Throwable ignored) { }
    try { lon = location?.longitude as Double } catch (Throwable ignored) { }

    if (lat == null || lon == null) {
        state.approximateAddressStatus = "Hub location coordinates are not configured."
        return
    }

    Map params = [
        uri: "https://nominatim.openstreetmap.org/reverse",
        query: [format: "jsonv2", lat: lat, lon: lon, zoom: 18, addressdetails: 1],
        headers: ["User-Agent": "Hubitat-PresenceManager-App/${app?.id ?: 'unknown'}"],
        timeout: 15
    ]

    state.approximateAddressStatus = "Looking up..."
    try {
        asynchttpGet("handleApproximateAddressResponse", params)
    } catch (Throwable t) {
        state.approximateAddressStatus = "Lookup failed to start: ${safeMessage(t.message)}"
    }
}

@SuppressWarnings("unused")
void handleApproximateAddressResponse(response, data) {
    try {
        if (response?.hasError()) {
            state.approximateAddressStatus = "Lookup failed: ${safeMessage(response.getErrorMessage())}"
            logWarn("Approximate address lookup failed: ${response.getErrorMessage()}")
            return
        }
        Map json = response.getJson() as Map
        Map address = (json?.address ?: [:]) as Map
        String composed = composeApproximateAddress(address)
        if (composed) {
            state.approximateAddress = composed
            state.approximateAddressStatus = "Looked up at ${timestamp()}"
        } else {
            state.approximateAddressStatus = "Lookup returned no usable address."
        }
    } catch (Throwable t) {
        state.approximateAddressStatus = "Could not parse lookup response: ${safeMessage(t.message)}"
        logWarn("Approximate address lookup parse error: ${safeMessage(t.message)}")
    }
}

// Deliberately excludes house number and postcode - just enough to be useful
// without displaying a precise street address on a page that could be shared.
String composeApproximateAddress(Map address) {
    if (!address) return ""
    String road = (address.road ?: address.pedestrian ?: address.footway ?: "").toString().trim()
    String locality = (address.suburb ?: address.city_district ?: address.town ?: address.village ?: address.city ?: address.county ?: "").toString().trim()
    List parts = [road, locality].findAll { it }
    return parts.join(", ")
}

// Returns just the value cell's contents - the "Location Lookup" label itself is
// supplied by the shared .pm-overall grid in statusHtml(), so both this row and the
// Overall Status row above it line up in the same auto-width label column.
String approximateAddressHtml() {
    if (!(showApproximateAddress == true)) return ""
    String addr = (state.approximateAddress ?: "").toString()
    if (!addr) return "<span style='color:#777;'>not run yet - use Advanced Configuration.</span>"
    return html(addr)
}

String approximateAddressStatusHtml() {
    String addr = (state.approximateAddress ?: "").toString()
    String status = (state.approximateAddressStatus ?: "").toString()
    String out = "<div style='font-size:0.9em'>"
    out += "Current: ${addr ? html(addr) : 'none looked up yet'}<br/>"
    if (status) out += "Status: ${html(status)}"
    out += "</div>"
    return out
}

// ---------------- Ping parsing ----------------

Map parsePingOutcome(def pingData, String raw) {
    Integer rx = firstIntegerFromCandidates([
        propertyValue(pingData, "packetsReceived"),
        propertyValue(pingData, "received"),
        propertyValue(pingData, "rx"),
        regexInt(raw, /(?i)(?:packetsReceived|received|rx)\s*[=:]\s*(\d+)/),
        regexInt(raw, /(?i)(\d+)\s+(?:packets\s+)?received/)
    ])

    Integer tx = firstIntegerFromCandidates([
        propertyValue(pingData, "packetsTransmitted"),
        propertyValue(pingData, "transmitted"),
        propertyValue(pingData, "tx"),
        regexInt(raw, /(?i)(?:packetsTransmitted|transmitted|tx)\s*[=:]\s*(\d+)/),
        regexInt(raw, /(?i)(\d+)\s+(?:packets\s+)?transmitted/)
    ])

    Integer avg = firstIntegerFromCandidates([
        propertyValue(pingData, "averageMs"),
        propertyValue(pingData, "avg"),
        propertyValue(pingData, "average"),
        propertyValue(pingData, "time"),
        regexInt(raw, /(?i)(?:avg|average|time)\s*[=:]\s*(\d+)/)
    ])

    String loss = normalisePacketLoss(firstStringFromCandidates([
        propertyValue(pingData, "packetLoss"),
        propertyValue(pingData, "loss"),
        regexString(raw, /(?i)(\d+(?:\.\d+)?)\s*%\s*(?:packet\s*)?loss/),
        regexString(raw, /(?i)(?:packetLoss|loss)\s*[=:]\s*(\d+(?:\.\d+)?%?)/)
    ]))

    Boolean reachable = false
    Boolean confident = false

    if (rx != null) {
        reachable = rx > 0
        confident = true
    } else if (loss) {
        reachable = loss != "100%"
        confident = true
    } else {
        String s = (raw ?: "").toLowerCase()
        if (s.contains("reachable") || s.contains("success") || s.contains("alive")) {
            reachable = true
            confident = true
        } else if (s.contains("unreachable") || s.contains("timeout") || s.contains("100% packet loss")) {
            reachable = false
            confident = true
        }
    }

    return [
        reachable: reachable,
        confident: confident,
        packetsReceived: rx,
        packetsTransmitted: tx,
        packetLoss: loss,
        averageMs: avg
    ]
}

def propertyValue(obj, String name) {
    if (obj == null || !name) return null
    try { return obj."${name}" } catch (Throwable ignored) { }
    try { return obj.getAt(name) } catch (Throwable ignored) { }
    try {
        if (obj instanceof Map) return obj[name]
    } catch (Throwable ignored) { }
    return null
}

Integer regexInt(String raw, String pattern) {
    if (!raw) return null
    try {
        def m = raw =~ pattern
        if (m.find()) return Math.round(Float.parseFloat(m.group(1).toString())) as Integer
    } catch (Throwable ignored) { }
    return null
}

String regexString(String raw, String pattern) {
    if (!raw) return ""
    try {
        def m = raw =~ pattern
        if (m.find()) return m.group(1).toString()
    } catch (Throwable ignored) { }
    return ""
}

Integer firstIntegerFromCandidates(List candidates) {
    for (Object candidate : (candidates ?: [])) {
        Integer value = integerFromValue(candidate)
        if (value != null) return value
    }
    return null
}

String firstStringFromCandidates(List candidates) {
    for (Object candidate : (candidates ?: [])) {
        String value = candidate == null ? "" : candidate.toString().trim()
        if (value) return value
    }
    return ""
}

Integer integerFromValue(Object value) {
    if (value == null) return null
    String s = value.toString().trim()
    if (!s) return null
    s = s.replaceAll("[^0-9.]", "")
    if (!s) return null

    try {
        return Math.round(Float.parseFloat(s)) as Integer
    } catch (Throwable ignored) {
        return null
    }
}

String normalisePacketLoss(String value) {
    String s = (value ?: "").toString().trim()
    if (!s) return ""
    s = s.replaceAll("[^0-9.]", "")
    if (!s) return ""
    try {
        Integer rounded = Math.round(Float.parseFloat(s)) as Integer
        return "${Math.max(0, Math.min(100, rounded))}%"
    } catch (Throwable ignored) {
        return ""
    }
}

// ---------------- Settings helpers ----------------

Integer personCountValue() {
    try {
        Integer value = ((personCount ?: "1") as Integer)
        return Math.max(1, Math.min(maxPeople(), value))
    } catch (Throwable ignored) {
        return 1
    }
}

Integer pingIntervalValue() {
    try { return ((pingIntervalSeconds ?: "300") as Integer) } catch (Throwable ignored) { return 300 }
}

Integer pingCountValue() {
    try { return ((pingCount ?: "3") as Integer) } catch (Throwable ignored) { return 3 }
}

Integer ipFailureThresholdValue() {
    try {
        Integer value = ((ipFailureThreshold ?: 1) as Integer)
        return Math.max(1, value)
    } catch (Throwable ignored) {
        return 1
    }
}

Integer arrivalDelayValue() {
    try {
        Integer value = ((arrivalDelaySeconds ?: 0) as Integer)
        return Math.max(0, value)
    } catch (Throwable ignored) {
        return 0
    }
}

Integer departureDelaySecondsValue() {
    try {
        Integer minutes = ((departureDelayMinutes ?: 10) as Integer)
        return Math.max(0, minutes) * 60
    } catch (Throwable ignored) {
        return 600
    }
}

Object guestModeDurationHoursRawValue() {
    def raw = settings["guestModeDurationHours"]
    if (raw == null || raw.toString().trim() == "") raw = guestModeDurationHours
    if (raw == null || raw.toString().trim() == "") raw = 4
    return raw
}

Boolean guestModeDurationHoursIsValid() {
    try {
        BigDecimal value = new BigDecimal(guestModeDurationHoursRawValue().toString().trim())
        if (value.compareTo(BigDecimal.ONE) < 0) return false
        return value.remainder(BigDecimal.ONE).compareTo(BigDecimal.ZERO) == 0
    } catch (Throwable ignored) {
        return false
    }
}

Integer guestModeDurationHoursValue() {
    try {
        if (!guestModeDurationHoursIsValid()) return 4
        BigDecimal value = new BigDecimal(guestModeDurationHoursRawValue().toString().trim())
        return Math.max(1, value.intValue())
    } catch (Throwable ignored) {
        return 4
    }
}

Long staleEvidenceHoursValue() {
    try {
        Integer hours = ((staleEvidenceHours ?: 48) as Integer)
        return Math.max(0, hours)
    } catch (Throwable ignored) {
        return 48L
    }
}

Integer personThreshold() { numericSetting("personPresentThreshold", 60, 0, 100) }
Integer houseThreshold() { numericSetting("housePresentThreshold", 60, 0, 100) }
Integer weightIp() { numericSetting("ipWeight", 100, 0, 100) }
Integer weightMobile() { numericSetting("mobilePresenceWeight", 100, 0, 100) }
Integer weightHouseSwitch() { numericSetting("houseSwitchWeight", 60, 0, 100) }

Integer numericSetting(String name, Integer defaultValue, Integer min, Integer max) {
    try {
        Integer value = (settings[name] ?: defaultValue) as Integer
        return Math.max(min, Math.min(max, value))
    } catch (Throwable ignored) {
        return defaultValue
    }
}

// ---------------- UI status ----------------


String applicationChildSwitchSummaryHtml() {
    def main = null
    try { main = outputDevice() } catch (Throwable ignored) { }
    def gm = existingGuestModeSwitchDevice()
    String mode = (outputMode ?: "child").toString()
    String modeLabel = "Managed child switch"
    if (mode == "existing") modeLabel = "Assigned existing switch"
    if (mode == "presence") modeLabel = "Assigned existing writable presence / aggregator device"

    String mainName = main ? (main.displayName ?: configuredChildName()) : "not configured"
    String guestName = gm ? (gm.displayName ?: configuredGuestModeChildName()) : "not yet created"

    String mainState = main ? (safeCurrentValue(main, "switch") ?: safeCurrentValue(main, "presence") ?: "unknown") : "not configured"
    String guestState = gm ? (safeCurrentValue(gm, "switch") ?: "unknown") : "not configured"

    String out = responsiveUiCssHtml()
    out += "<div class='pm-table-wrap'><table class='pm-scroll-table'>"
    out += headerRow(["Switch", "Current name", "Current state / assignment"])
    out += dataRow(["Main status target", html(mainName), "${html(mainState)}<br/><span style='color:#777'>${html(modeLabel)}</span>"])
    out += dataRow(["Guest Mode child switch", html(guestName), "${html(guestState)}<br/><span style='color:#777'>Managed child switch</span>"])
    out += "</table></div>"
    return out
}

String guestModeMainTimerHtml() {
    Integer hours = guestModeDurationHoursValue()
    Long until = (state.guestModeUntil ?: 0L) as Long
    String durationText = "${hours} hour${hours == 1 ? '' : 's'}"
    String timerText = ""
    if (until && until > now()) {
        timerText = "active - ends at ${formatEpochMs(until)} (${remainingTimeText(until)} remaining)"
    } else {
        timerText = "not active - if started now, it will end at ${formatEpochMs(now() + (hours * 60L * 60L * 1000L))}"
    }

    String out = responsiveUiCssHtml()
    out += "<div class='pm-desktop'><div class='pm-table-wrap'>"
    out += "<table class='pm-kv-table'>"
    out += rowHtml("Selected duration", durationText)
    out += rowHtml("Timer", timerText)
    out += "</table>"
    out += "</div></div>"

    out += "<div class='pm-mobile'>"
    out += "<div class='pm-card'>"
    out += mobileFieldHtml("Selected duration", html(durationText))
    out += mobileFieldHtml("Timer", html(timerText))
    out += "</div>"
    out += "</div>"
    return out
}

String remainingTimeText(Long untilMs) {
    Long remainingMs = Math.max(0L, (untilMs ?: 0L) - now())
    Long totalMinutes = Math.round(remainingMs / 60000.0) as Long
    Long hours = Math.floor(totalMinutes / 60.0) as Long
    Long minutes = totalMinutes % 60L
    if (hours > 0L) return "${hours}h ${minutes}m"
    return "${minutes}m"
}

String statusHtml() {
    processExpiredPendingActionIfDue("status page refresh")
    Boolean manualSnapshot = manualDashboardSnapshotActive()
    Map result = evaluateAllEvidence(manualSnapshot)
    if (!manualSnapshot) scheduleEvaluationIfSummaryOutOfSync(result)
    List peopleForStatus = result.people ?: []
    List houseDevices = asList(houseEvidenceSwitches)

    String out = ""
    out += responsiveUiCssHtml()
    out += "<div class='pm-overall'>"
    out += "<div class='pm-overall-label'>Overall Status</div><div>${overallStatusHtml(result)}</div>"
    String addressValue = approximateAddressHtml()
    if (addressValue) out += "<div class='pm-overall-label'>Location Lookup</div><div>${addressValue}</div>"
    out += "</div><br/>"

    out += "<b>Occupation Telemetry</b><br/>"
    out += statusTelemetryDesktopHtml(peopleForStatus, houseDevices, manualSnapshot)
    out += statusTelemetryMobileHtml(peopleForStatus, houseDevices, manualSnapshot)
    return out
}

String statusTelemetryDesktopHtml(List peopleForStatus, List houseDevices, Boolean manualSingleSweepIp = false) {
    // pm-scroll-table: auto width, no table-layout:fixed, so columns size to their
    // actual content instead of a fixed percentage split. Every table in this app
    // follows this convention now - see the pm-scroll-table/pm-scroll-table-wrap/
    // pm-kv-table comments in responsiveUiCssHtml() for the three variants and when
    // each applies.
    String out = "<div class='pm-desktop'><div class='pm-table-wrap'>"
    out += "<table class='pm-scroll-table'>"
    out += headerRow(["User / System", "Effective Status", "Hubitat / 3rd Party Presence", "LAN IP"])

    if (!peopleForStatus && !houseDevices) {
        out += dataRow(["<span style='color:#777;font-weight:bold;'>Pending</span>", "", "", ""])
    }

    peopleForStatus.each { Map p ->
        def dev = (p.presenceDevices ?: []) ? (p.presenceDevices[0]) : null
        String effective = effectivePersonStatusHtml(p)
        String geo = dev ? homeDepartedFromPresenceHtml(safeCurrentValue(dev, "presence") ?: "unknown", isEvidenceStale(dev, "presence")) : ""
        String ip = (p.ips ?: []) ? (p.ips[0] ?: "").toString() : ""
        String ipCell = ip ? "${html(ip)} - ${lanIpPresenceHtml(ip, ((state.ipStatus ?: [:]) as Map)[ip] as Map, manualSingleSweepIp)}" : ""
        out += dataRow([html(p.name ?: ""), effective, geo, ipCell])
    }

    houseDevices.eachWithIndex { dev, Integer idx ->
        String value = safeCurrentValue(dev, "switch") ?: "unknown"
        String systemName = dev?.displayName ?: "3rd Party ${idx + 1}"
        String serviceStatus = homeDepartedFromSwitchHtml(value, isEvidenceStale(dev, "switch"))
        out += dataRow([html(systemName), serviceStatus, serviceStatus, ""])
    }

    out += "</table></div></div>"
    return out
}

String statusTelemetryMobileHtml(List peopleForStatus, List houseDevices, Boolean manualSingleSweepIp = false) {
    String out = "<div class='pm-mobile'>"

    if (!peopleForStatus && !houseDevices) {
        out += "<div class='pm-card'><div class='pm-card-title'>Pending</div><div class='pm-muted'>No users or Third Party Services are configured yet.</div></div>"
    }

    peopleForStatus.each { Map p ->
        def dev = (p.presenceDevices ?: []) ? (p.presenceDevices[0]) : null
        String effective = effectivePersonStatusHtml(p)
        String geo = dev ? homeDepartedFromPresenceHtml(safeCurrentValue(dev, "presence") ?: "unknown", isEvidenceStale(dev, "presence")) : "<span class='pm-muted'>none configured</span>"
        String ip = (p.ips ?: []) ? (p.ips[0] ?: "").toString() : ""
        String ipCell = ip ? "${html(ip)} - ${lanIpPresenceHtml(ip, ((state.ipStatus ?: [:]) as Map)[ip] as Map, manualSingleSweepIp)}" : "<span class='pm-muted'>none configured</span>"

        out += "<div class='pm-card'>"
        out += "<div class='pm-card-title'>${html(p.name ?: '')}</div>"
        out += mobileFieldHtml("Effective Status", effective)
        out += mobileFieldHtml("Hubitat / 3rd Party Presence", geo)
        out += mobileFieldHtml("LAN IP", ipCell)
        out += "</div>"
    }

    houseDevices.eachWithIndex { dev, Integer idx ->
        String value = safeCurrentValue(dev, "switch") ?: "unknown"
        String systemName = dev?.displayName ?: "3rd Party ${idx + 1}"
        String serviceStatus = homeDepartedFromSwitchHtml(value, isEvidenceStale(dev, "switch"))
        out += "<div class='pm-card'>"
        out += "<div class='pm-card-title'>${html(systemName)}</div>"
        out += mobileFieldHtml("Effective Status", serviceStatus)
        out += mobileFieldHtml("Third Party Presence", serviceStatus)
        out += mobileFieldHtml("LAN IP", "<span class='pm-muted'>not applicable</span>")
        out += "</div>"
    }

    out += "</div>"
    return out
}

String overallStatusHtml(Map result) {
    String override = manualOverrideValue()
    if (override == "occupied") return "<span style='color:green;font-weight:bold;'>Home (FORCED)</span>"
    if (override == "empty") return "<span style='color:red;font-weight:bold;'>Away (FORCED)</span>"

    Long until = (state.guestModeUntil ?: 0L) as Long
    if (guestModeActive()) {
        if (until && until > now()) return "<span style='color:#1a5cff;font-weight:bold;'>Guest Mode until ${html(formatEpochMsShort(until))}</span>"
        return "<span style='color:#1a5cff;font-weight:bold;'>Guest Mode active</span>"
    }

    if (result?.hasConfiguredPresenceSources != true) {
        return "<span style='color:#777;font-weight:bold;'>Pending user and 3rd party systems configuration</span>"
    }

    String pending = (state.pendingAction ?: "").toString().toLowerCase()
    String value = summaryOccupancyValue(result)
    if (value == "occupied") {
        if (pending == "empty") return "<span style='color:green;font-weight:bold;'>Home</span> <span style='color:#777;font-weight:bold;'>(Away pending - ${html(pendingDelayRemainingText('departure'))})</span>"
        return "<span style='color:green;font-weight:bold;'>Home</span>"
    }
    if (value == "empty") {
        if (pending == "occupied") return "<span style='color:red;font-weight:bold;'>Away</span> <span style='color:#777;font-weight:bold;'>(Home pending - ${html(pendingDelayRemainingText('arrival'))})</span>"
        return "<span style='color:red;font-weight:bold;'>Away</span>"
    }
    if (pending == "occupied") return "<span style='color:#777;font-weight:bold;'>Home pending - ${html(pendingDelayRemainingText('arrival'))}</span>"
    if (pending == "empty") return "<span style='color:#777;font-weight:bold;'>Away pending - ${html(pendingDelayRemainingText('departure'))}</span>"
    return "<span style='color:#777;font-weight:bold;'>Unknown</span>"
}

String effectivePersonStatusHtml(Map p) {
    Integer score = 0
    try { score = (p?.score ?: 0) as Integer } catch (Throwable ignored) { score = 0 }
    if (p?.present == true) return "<span style='color:green;font-weight:bold;'>Home</span> <span style='color:#777'>(${score}%)</span>"
    return "<span style='color:red;font-weight:bold;'>Departed</span> <span style='color:#777'>(${score}%)</span>"
}

String pendingDelayRemainingText(String delayLabel) {
    Long dueMs = pendingDueMsValue()
    if (dueMs <= 0L) return "--:-- ${delayLabel} delay remaining"

    Long remainingMs = dueMs - now()
    if (remainingMs < 0L) remainingMs = 0L

    Long remainingSeconds = Math.ceil((remainingMs as Double) / 1000D) as Long
    return "${formatDurationMmSs(remainingSeconds)} ${delayLabel} delay remaining"
}

Long pendingDueMsValue() {
    try { return ((state.pendingDueMs ?: 0L) as Long) } catch (Throwable ignored) { return 0L }
}

String formatDurationMmSs(Long totalSeconds) {
    if (totalSeconds == null || totalSeconds < 0L) totalSeconds = 0L
    Long minutes = totalSeconds.intdiv(60) as Long
    Long seconds = totalSeconds % 60L
    return "${minutes.toString().padLeft(2, '0')}:${seconds.toString().padLeft(2, '0')}"
}

// stale=true means this reading exists and looks positive, but evaluatePerson()/
// evaluateHouseholdEvidence() excluded it from the score for being too old to trust
// (isEvidenceStale()). Without flagging that here, the dashboard can show "Home" in
// this column right next to "Departed (0%)" in Effective Status with nothing on
// screen explaining why they disagree - they're both correct, just answering
// different questions ("what does the sensor currently say" vs "what counts").
String homeDepartedFromPresenceHtml(String value, Boolean stale = false) {
    String normalised = (value ?: "unknown").toString().toLowerCase()
    if (normalised == "present") {
        if (stale) return "<span style='color:#b36b00;font-weight:bold;'>Home (stale, not counted)</span>"
        return "<span style='color:green;font-weight:bold;'>Home</span>"
    }
    if (normalised == "not present" || normalised == "not_present" || normalised == "departed") return "<span style='color:red;font-weight:bold;'>Departed</span>"
    return html(value ?: "unknown")
}

String homeDepartedFromSwitchHtml(String value, Boolean stale = false) {
    String normalised = (value ?: "unknown").toString().toLowerCase()
    if (normalised == "on") {
        if (stale) return "<span style='color:#b36b00;font-weight:bold;'>Home (stale, not counted)</span>"
        return "<span style='color:green;font-weight:bold;'>Home</span>"
    }
    if (normalised == "off") return "<span style='color:red;font-weight:bold;'>Departed</span>"
    return html(value ?: "unknown")
}

String lanIpPresenceHtml(String ip, Map row, Boolean manualSingleSweepIp = false) {
    // On the 30-second post-Refresh-data screen window, the LAN IP column must
    // show the exact result from the sweep that just completed. It must not
    // carry forward a previous success under the normal failure threshold.
    if (manualSingleSweepIp == true) {
        if (row?.lastReachable == true) return "<span style='color:green;font-weight:bold;'>present</span>"
        if ((row?.lastResult ?: "").toString() == "unreachable") return "<span style='color:red;font-weight:bold;'>unreachable</span>"
        return html((row?.lastResult ?: "not checked").toString())
    }

    if (ipIsReachableAndFresh(row)) return "<span style='color:green;font-weight:bold;'>present</span>"
    String resultText = (row?.lastResult ?: "not checked").toString()
    if (resultText == "unreachable") return "<span style='color:red;font-weight:bold;'>unreachable</span>"
    // Same gap as homeDepartedFromPresenceHtml() above: the last sweep found this IP
    // reachable, but it's aged past ipIsReachableAndFresh()'s freshness window (or the
    // ping schedule itself stalled - see ensurePingScheduleNotStuck()), so the score
    // doesn't count it even though this raw result still reads positive.
    if (row?.lastReachable == true) return "<span style='color:#b36b00;font-weight:bold;'>reachable (stale, not counted)</span>"
    return html(resultText)
}

// Hub cost: one in-memory read and one write of state.personStatusSnapshot; adds a
// history row only on a reported change.
void recordUserStatusChanges(Map result) {
    Map previous = (state.personStatusSnapshot ?: [:]) as Map
    Map next = [:]
    Long nowMs = now()
    Integer departureHoldSeconds = userDepartureReportHoldSeconds()

    (result?.people ?: []).each { Map p ->
        String key = "person${p.index}"
        String name = (p.name ?: "Person ${p.index}").toString()
        String liveStatus = p.present == true ? "Home" : "Departed"
        Integer score = (p.score ?: 0) as Integer

        Map prior = [:]
        def priorRaw = previous[key]
        if (priorRaw instanceof Map) prior = priorRaw as Map
        else if (priorRaw) prior = [reportedStatus: priorRaw.toString(), status: priorRaw.toString()]

        String reportedStatus = (prior.reportedStatus ?: prior.status ?: "").toString()
        String candidateStatus = (prior.candidateStatus ?: "").toString()
        Long candidateSinceMs = longValue(prior.candidateSinceMs, 0L)

        if (!reportedStatus) {
            reportedStatus = liveStatus
            addHistory("user status", "${name}: ${reportedStatus}", key)
            candidateStatus = ""
            candidateSinceMs = 0L
        } else if (reportedStatus != liveStatus) {
            if (liveStatus == "Home") {
                reportedStatus = "Home"
                candidateStatus = ""
                candidateSinceMs = 0L
                addHistory("user status", "${name}: Home", key)
            } else {
                if (candidateStatus != "Departed") {
                    candidateStatus = "Departed"
                    candidateSinceMs = nowMs
                }

                Long dueMs = candidateSinceMs + (departureHoldSeconds * 1000L)
                if (nowMs >= dueMs) {
                    reportedStatus = "Departed"
                    candidateStatus = ""
                    candidateSinceMs = 0L
                    addHistory("user status", "${name}: Departed", key)
                }
            }
        } else {
            candidateStatus = ""
            candidateSinceMs = 0L
        }

        next[key] = [
            name: name,
            status: reportedStatus,
            reportedStatus: reportedStatus,
            liveStatus: liveStatus,
            candidateStatus: candidateStatus,
            candidateSinceMs: candidateSinceMs,
            score: score
        ]
    }

    state.personStatusSnapshot = next
}

Integer userDepartureReportHoldSeconds() {
    Integer pingPlusBuffer = pingIntervalValue() + 30
    Integer departureDelay = departureDelaySecondsValue()
    Integer hold = departureDelay > 0 ? Math.min(departureDelay, pingPlusBuffer) : pingPlusBuffer
    return Math.max(60, Math.min(600, hold))
}

Long longValue(Object value, Long fallback = 0L) {
    if (value == null) return fallback
    try { return value as Long } catch (Throwable ignored) { }
    try { return Long.parseLong(value.toString()) } catch (Throwable ignored) { }
    return fallback
}

// Hub cost: one in-memory read and one write of state.thirdPartyStatusSnapshot.
void recordThirdPartyStatusChanges(Map result) {
    Map previous = (state.thirdPartyStatusSnapshot ?: [:]) as Map
    Map next = [:]

    ((result?.household?.providers ?: []) as List).each { Map provider ->
        String key = (provider.key ?: provider.name ?: "thirdParty").toString()
        String name = (provider.name ?: "Third Party Provider").toString()
        String status = (provider.status ?: "Departed").toString()
        String priorStatus = ""

        def prior = previous[key]
        if (prior instanceof Map) priorStatus = (prior.status ?: "").toString()
        else if (prior) priorStatus = prior.toString()

        next[key] = [name: name, status: status]

        if (!priorStatus || priorStatus != status) {
            addHistory("third party status", "${name}: ${status}", key)
        }
    }

    state.thirdPartyStatusSnapshot = next
}

String deviceHistoryKey(dev) {
    if (!dev) return "unknown"
    try { return dev.id?.toString() ?: dev.displayName?.toString() ?: "unknown" } catch (Throwable ignored) { return dev.displayName?.toString() ?: "unknown" }
}

String activityReportHtml() {
    List history = reportableHistoryRows(historyRows())
    if (!history) return responsiveUiCssHtml() + "No report events recorded yet."

    String out = responsiveUiCssHtml()
    out += "<div class='pm-desktop'><div class='pm-table-wrap'>"
    out += "<table class='pm-scroll-table-wrap'>"
    out += headerRow(["Time", "Event", "Detail"])
    history.take(historyLimitValue()).each { Map row ->
        out += dataRow([html(row.time ?: ""), historyTypeLabel(row.type), html(row.message ?: "")])
    }
    out += "</table></div></div>"

    out += "<div class='pm-mobile'>"
    history.take(historyLimitValue()).each { Map row ->
        out += "<div class='pm-event-card'>"
        out += "<div class='pm-event-time'>${html(row.time ?: '')}</div>"
        out += "<div class='pm-event-type'>${historyTypeLabel(row.type)}</div>"
        out += "<div class='pm-value'>${html(row.message ?: '')}</div>"
        out += "</div>"
    }
    out += "</div>"
    return out
}

// ---------------- Presence report ----------------

Integer presenceReportDayCount() { return 90 }

Long presenceReportDayStartMs(Integer daysAgo) {
    Calendar cal = Calendar.getInstance(location.timeZone)
    cal.setTimeInMillis(now())
    cal.set(Calendar.HOUR_OF_DAY, 0)
    cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
    cal.add(Calendar.DAY_OF_MONTH, -daysAgo)
    return cal.getTimeInMillis()
}

String presenceReportDayLabel(Long dayStartMsValue) {
    return new Date(dayStartMsValue).format("yyyy-MM-dd", location.timeZone)
}

// Older rows written before the timeMs field existed only have the display "time"
// string. Parse that back out with the same timezone timestamp() used to write it,
// rather than dropping those rows - a person who has been continuously Home since
// before timeMs started being recorded has no *new* Home transition to log
// (recordUserStatusChanges only fires on an actual change), so their only Home
// event on record may predate timeMs entirely. Without this fallback the report
// would show 00:00 for them indefinitely, until they next actually leave and come back.
Long historyRowTimeMs(Map row) {
    if (row.timeMs != null) {
        try { return row.timeMs as Long } catch (Throwable ignored) { }
    }
    String timeText = (row.time ?: "").toString()
    if (!timeText) return null
    try {
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
        sdf.setTimeZone(location.timeZone)
        return sdf.parse(timeText).time
    } catch (Throwable ignored) {
        return null
    }
}

// Reconstructs a person's Home intervals from their "user status" Activity Report
// rows (added by recordUserStatusChanges, keyed by dedupeKey "person<index>"). Rows
// from before a person was deleted and their slot reused by someone else keep the
// same "person<index>" dedupeKey, so a report window spanning that deletion can
// briefly attribute the deleted person's old hours to whoever now occupies that
// slot. Narrow, known limitation - not fixed here, same root cause as the
// personStatusSnapshot reindex-on-delete elsewhere in this file, just not
// retroactive to old rows.
// rows: the decoded history (historyRows()), passed in so a report decodes it once
// rather than once per person.
List<Map> personHomeIntervalsMs(String dedupeKey, List<Map> rows = null) {
    List<Map> timed = (rows != null ? rows : historyRows()).findAll { Map row ->
        (row.type ?: "") == "user status" && (row.dedupeKey ?: "") == dedupeKey
    }.collect { Map row ->
        [row: row, ms: historyRowTimeMs(row)]
    }.findAll { it.ms != null }
    timed = timed.sort { it.ms as Long }

    List<Map> intervals = []
    Long openStart = null
    timed.each { Map t ->
        Map row = t.row as Map
        Boolean isHome = (row.message ?: "").toString().endsWith(": Home")
        Long eventMs = t.ms as Long
        if (isHome) {
            if (openStart == null) openStart = eventMs
        } else if (openStart != null) {
            intervals << [start: openStart, end: eventMs]
            openStart = null
        }
    }
    if (openStart != null) intervals << [start: openStart, end: now()]
    return intervals
}

Long overlapMs(List<Map> intervals, Long windowStart, Long windowEnd) {
    Long total = 0L
    intervals.each { Map iv ->
        Long start = Math.max(iv.start as Long, windowStart)
        Long end = Math.min(iv.end as Long, windowEnd)
        if (end > start) total += (end - start)
    }
    return total
}

// Presence Report only - rounds to the nearest 15 minutes (900000ms) in one step
// rather than rounding to the minute first, to avoid double-rounding drift. Shared
// by formatHoursMinutes() and the day-trimming "hasData" check in
// presenceReportHtml() so a day that rounds down to 00:00 for everyone is treated
// as empty for trimming purposes too, not just for display.
Long roundedQuarterHourMinutes(Long totalMs) {
    Long safeMs = (totalMs == null || totalMs < 0L) ? 0L : totalMs
    Long quarterHours = Math.round(safeMs / 900000.0) as Long
    return quarterHours * 15L
}

String formatHoursMinutes(Long totalMs) {
    Long totalMinutes = roundedQuarterHourMinutes(totalMs)
    Long hours = totalMinutes.intdiv(60) as Long
    Long minutes = totalMinutes % 60L
    return "${hours.toString().padLeft(2, '0')}:${minutes.toString().padLeft(2, '0')}"
}

// Shared by presenceReportHtml() and the CSV export so both render from exactly
// the same self-heal/day-window/trim logic instead of two copies that could drift
// out of sync - a trimming/rounding split between two copies of this logic was
// already a real bug here once.
Map presenceReportData() {
    List<Map> people = personProfiles()
    if (!people) return [people: [], visibleRows: [], totalsByKey: [:]]

    Integer dayCount = presenceReportDayCount()
    Long nowMs = now()
    Map snapshot = (state.personStatusSnapshot ?: [:]) as Map

    Map<String, List<Map>> intervalsByKey = [:]
    List<Map> rows = historyRows()
    people.each { Map p ->
        String key = "person${p.index}"
        List<Map> intervals = personHomeIntervalsMs(key, rows)

        // Self-heal: if this person is definitely Home right now (per the live
        // snapshot) but nothing in their reconstructed intervals actually covers
        // "now" - either history was cleared, or their anchor row aged out of the
        // retention cap over time - re-seed a fresh anchor so this gap can't persist
        // indefinitely. Doesn't fabricate any past hours: the synthetic interval is
        // zero-width, it only gives future renders something real to build on.
        def entry = snapshot[key]
        String liveStatus = (entry instanceof Map) ? (entry.status ?: entry.reportedStatus ?: "").toString() : ""
        Boolean hasOpenNow = intervals.any { (it.end as Long) >= (nowMs - 5000L) }
        if (liveStatus == "Home" && !hasOpenNow) {
            addHistory("user status", "${p.name}: Home", key)
            intervals = intervals + [[start: nowMs, end: nowMs]]
        }

        intervalsByKey[key] = intervals
    }

    // Build every day bucket first, then drop the trailing run of days where nobody
    // has any recorded time at all (e.g. before this instance existed, or before
    // these people were configured), rather than always rendering the full window
    // padded out with rows nothing can ever fill in. A genuine 00:00 day that falls
    // *within* the tracked range (sandwiched between days that do have data) is kept
    // - that's real information, not padding. Today is always kept even if empty.
    List<Map> dayRows = []
    for (int daysAgo = 0; daysAgo < dayCount; daysAgo++) {
        Long dayStart = presenceReportDayStartMs(daysAgo)
        Long dayEnd = (daysAgo == 0) ? nowMs : (dayStart + (24L * 60L * 60L * 1000L))
        Map<String, Long> msValues = [:]
        Boolean hasData = false
        people.each { Map p ->
            String key = "person${p.index}"
            Long ms = overlapMs(intervalsByKey[key], dayStart, dayEnd)
            msValues[key] = ms
            if (roundedQuarterHourMinutes(ms) > 0L) hasData = true
        }
        String label = presenceReportDayLabel(dayStart) + (daysAgo == 0 ? " (today, so far)" : "")
        dayRows << [label: label, msValues: msValues, hasData: hasData]
    }

    Integer lastDataIndex = -1
    for (int i = dayRows.size() - 1; i >= 0; i--) {
        if ((dayRows[i] as Map).hasData == true) { lastDataIndex = i; break }
    }
    List<Map> visibleRows = lastDataIndex >= 0 ? dayRows.subList(0, lastDataIndex + 1) : [dayRows[0]]

    Map<String, Long> totalsByKey = [:]
    people.each { Map p -> totalsByKey["person${p.index}"] = 0L }
    visibleRows.each { Map row ->
        Map<String, Long> msValues = row.msValues as Map
        people.each { Map p ->
            String key = "person${p.index}"
            totalsByKey[key] = (totalsByKey[key] ?: 0L) + ((msValues[key] ?: 0L) as Long)
        }
    }

    return [people: people, visibleRows: visibleRows, totalsByKey: totalsByKey]
}

String presenceReportTotalLabel(Integer visibleRowCount) {
    return "Total (${visibleRowCount} day${visibleRowCount == 1 ? '' : 's'})"
}

String presenceReportHtml() {
    Map data = presenceReportData()
    List<Map> people = data.people as List<Map>
    if (!people) return responsiveUiCssHtml() + "No users configured yet."
    List<Map> visibleRows = data.visibleRows as List<Map>
    Map<String, Long> totalsByKey = data.totalsByKey as Map
    String totalLabel = presenceReportTotalLabel(visibleRows.size())

    String out = responsiveUiCssHtml()
    out += "<div class='pm-table-wrap'>"
    out += "<table class='pm-scroll-table'>"
    out += "<tr><th class='pm-date-col'>Date</th>" + people.collect { Map p -> "<th class='pm-hours-col'>${html(p.name ?: '')}</th>" }.join("") + "</tr>"
    visibleRows.each { Map row ->
        Map<String, Long> msValues = row.msValues as Map
        out += "<tr><td class='pm-date-col'>${html(row.label)}</td>" + people.collect { Map p -> "<td class='pm-hours-col'>${html(formatHoursMinutes((msValues["person${p.index}"] ?: 0L) as Long))}</td>" }.join("") + "</tr>"
    }
    out += "<tr class='pm-total-row'><td class='pm-date-col'>${totalLabel}</td>" + people.collect { Map p -> "<td class='pm-hours-col'>${html(formatHoursMinutes(totalsByKey["person${p.index}"] ?: 0L))}</td>" }.join("") + "</tr>"
    out += "</table>"
    out += "</div>"
    out += presenceReportCsvLinkHtml(people, visibleRows, totalsByKey, totalLabel)
    return out
}

String csvField(String value) {
    String v = (value ?: "").toString()
    if (v.contains(",") || v.contains("\"") || v.contains("\n")) {
        return "\"" + v.replace("\"", "\"\"") + "\""
    }
    return v
}

// Excel/Sheets/Numbers all auto-detect colon-separated text like "24:00" as a time
// and a plain date-shaped string like "2026-08-01" as a date, then reformat/display
// it their own way regardless of what the CSV actually said (a synthetic trailing
// ":00" for seconds on the time; "####" when a date doesn't fit a narrow column, or
// worse, a locale-dependent day/month swap). Wrapping the value in a ="..." formula
// is the standard cross-tool trick to force literal text instead - all three treat
// a cell starting with = as a formula, and one that just returns a quoted string
// displays and copies as exactly that string, with no reinterpretation.
String csvForceText(String value) {
    return "=\"${(value ?: '').toString()}\""
}

String presenceReportCsvText(List<Map> people, List<Map> visibleRows, Map<String, Long> totalsByKey, String totalLabel) {
    StringBuilder csv = new StringBuilder()
    csv << "Date," << people.collect { Map p -> csvField(p.name ?: "") }.join(",") << "\n"
    visibleRows.each { Map row ->
        Map<String, Long> msValues = row.msValues as Map
        csv << csvField(csvForceText(row.label as String)) << "," << people.collect { Map p -> csvField(csvForceText(formatHoursMinutes((msValues["person${p.index}"] ?: 0L) as Long))) }.join(",") << "\n"
    }
    csv << csvField(csvForceText(totalLabel)) << "," << people.collect { Map p -> csvField(csvForceText(formatHoursMinutes(totalsByKey["person${p.index}"] ?: 0L))) }.join(",") << "\n"
    return csv.toString()
}

// A data: URI download link needs no OAuth/mappings endpoint on the app - the CSV
// text is embedded directly in the page and the browser saves it locally when
// tapped. Untested on-hub: whether Hubitat's paragraph() renderer and the mobile
// app's own browser both preserve a data: href and honour the download attribute
// is not something that can be confirmed without trying it live.
String presenceReportCsvLinkHtml(List<Map> people, List<Map> visibleRows, Map<String, Long> totalsByKey, String totalLabel) {
    if (!people || !visibleRows) return ""
    String csvText = presenceReportCsvText(people, visibleRows, totalsByKey, totalLabel)
    String encoded = java.net.URLEncoder.encode(csvText, "UTF-8").replace("+", "%20")
    return "<div style='margin-top:8px;'><a href='data:text/csv;charset=utf-8,${encoded}' download='presence_report.csv'>Download CSV</a></div>"
}

String decisionDetailHtml() {
    Map result = evaluateAllEvidence()
    Map ipMap = (state.ipStatus ?: [:]) as Map
    def output = null
    try { output = outputDevice() } catch (Throwable ignored) { }
    def gm = existingGuestModeSwitchDevice()

    String out = responsiveUiCssHtml()
    out += "<b>Decision detail</b><br/>"
    out += "<div class='pm-table-wrap'><table class='pm-kv-table'>"
    out += rowHtml("Current occupancy", state.currentOccupancy ?: "unknown")
    out += rowHtml("Last committed occupancy", committedOccupancyState())
    out += rowHtml("Confidence", "${state.currentConfidence ?: 0}%")
    out += rowHtml("Main status target", output ? output.displayName : "not configured")
    out += rowHtml("Manual override", manualOverrideStatusText())
    out += rowHtml("Guest Mode", guestModeActive() ? "active" : "inactive")
    out += rowHtml("Guest Mode switch", gm ? "${gm.displayName} = ${safeCurrentValue(gm, 'switch') ?: 'unknown'}" : "not configured")
    out += rowHtml("Guest Mode timer", state.guestModeUntilText ?: "not active")
    out += rowHtml("Pending action", state.pendingAction ?: "none")
    out += rowHtml("Pending schedule", state.pendingScheduleStatus ?: "")
    out += rowHtml("Last ping scheduled", state.lastPingScheduled ?: "")
    out += rowHtml("Evidence watchdog schedule", state.evidenceWatchdogScheduleStatus ?: "")
    out += rowHtml("Presence subscriptions", state.presenceSubscriptionSummary ?: "none")
    out += rowHtml("Switch subscriptions", state.switchSubscriptionSummary ?: "none")
    out += rowHtml("Last evidence event", state.lastEvidenceEvent ?: "none")
    out += rowHtml("Last subscription refresh", state.lastSubscriptionRefresh ?: "")
    out += rowHtml("Last decision", state.lastDecision ?: "")
    out += rowHtml("Last changed", state.lastChanged ?: "")
    out += rowHtml("Last evaluation", state.lastEvaluation ?: "")
    out += rowHtml("Notification devices", notificationDeviceSummaryText())
    out += rowHtml("Last notification", state.lastNotificationText ? "${state.lastNotificationText} at ${state.lastNotificationTime ?: ''}" : "none")
    out += rowHtml("Last notification attempt", state.lastNotificationAttemptText ? "${state.lastNotificationAttemptText} at ${state.lastNotificationAttemptTime ?: ''}; devices=${state.lastNotificationAttemptDevices ?: 0}; accepted=${state.lastNotificationAcceptedCount ?: 0}${state.lastNotificationFailure ? '; error=' + state.lastNotificationFailure : ''}" : "none")
    out += rowHtml("Evidence summary", result.summary ?: "")
    out += "</table></div><br/>"

    out += "<b>People, phone presence and IP decision inputs</b><br/>"
    out += "<div class='pm-table-wrap'><table class='pm-scroll-table'>"
    out += headerRow(["Person", "Hubitat mobile app geolocation presence sensor", "Configured IP", "Score", "Present", "Evidence", "Ignored"])
    (result.people ?: []).each { Map p ->
        List mobileNames = (p.presenceDevices ?: []).collect { html(it?.displayName ?: "") }.findAll { it }
        List ipNames = (p.ips ?: []).collect { html(it ?: "") }.findAll { it }
        out += dataRow([
            html(p.name ?: ""),
            mobileNames ? mobileNames.join("<br/>") : "none configured",
            ipNames ? ipNames.join("<br/>") : "none configured",
            "${p.score ?: 0}%",
            p.present ? "yes" : "no",
            (p.evidence ?: []).collect { html(it) }.join("<br/>") ?: "none",
            (p.ignored ?: []).collect { html(it) }.join("<br/>") ?: "none"
        ])
    }
    out += "</table></div><br/>"

    out += "<b>Third Party Services</b><br/>"
    out += "<div class='pm-table-wrap'><table class='pm-scroll-table'>"
    out += headerRow(["Device", "Status", "Stale", "Evidence"])
    List houseDevices = asList(houseEvidenceSwitches)
    if (houseDevices) {
        houseDevices.each { dev ->
            String value = safeCurrentValue(dev, "switch") ?: "unknown"
            Boolean stale = isEvidenceStale(dev, "switch")
            out += dataRow([
                html(dev?.displayName ?: ""),
                thirdPartyServiceStatusHtml(value),
                stale ? "yes" : "no",
                (value == "on" && !stale) ? "counts as Third Party Services" : "not currently counted"
            ])
        }
    } else {
        out += dataRow(["none configured", "", "", ""])
    }
    out += "</table></div><br/>"

    out += "<b>IP status</b><br/>"
    out += "<div class='pm-table-wrap'><table class='pm-scroll-table'>"
    out += headerRow(["IP", "Result", "Failures", "Rx/Tx", "Loss", "Avg ms", "Last checked", "Error"])
    if (ipMap) {
        ipMap.keySet().sort().each { String ip ->
            Map row = ipMap[ip] as Map
            out += dataRow([
                html(ip),
                html(row?.lastResult ?: "not checked"),
                row?.failureCount ?: 0,
                "${row?.packetsReceived ?: ''}/${row?.packetsTransmitted ?: ''}",
                html(row?.packetLoss ?: ""),
                row?.averageMs ?: "",
                html(row?.lastChecked ?: ""),
                html(row?.error ?: "")
            ])
        }
    } else {
        out += dataRow(["none", "No IP addresses configured", "", "", "", "", "", ""])
    }
    out += "</table></div>"

    return out
}

String summaryOccupancyValue(Map result) {
    String override = manualOverrideValue()
    if (override == "occupied") return "occupied"
    if (override == "empty") return "empty"
    if (result?.hasConfiguredPresenceSources != true && result?.guestModeActive != true) return "pending_config"
    return committedOccupancyState()
}

String committedOccupancyState() {
    String committed = (state.lastOverallCommittedState ?: "").toString().toLowerCase()
    if (committed in ["occupied", "empty"]) return committed

    String current = (state.currentOccupancy ?: "unknown").toString().toLowerCase()
    if (current in ["occupied", "empty"]) return current
    return "unknown"
}

void scheduleEvaluationIfSummaryOutOfSync(Map result) {
    if (manualOverrideActive()) return
    if (result?.hasConfiguredPresenceSources != true && result?.guestModeActive != true) return
    String desired = ""
    if (result?.occupied == true) desired = "occupied"
    else if (result?.allAbsent == true) desired = "empty"
    if (!desired) return

    String current = (state.currentOccupancy ?: "unknown").toString().toLowerCase()
    if (current != desired) {
        state.lastDecision = "Evaluation queued from status summary - live evidence indicates ${desired}"
        runIn(1, "evaluateFromSchedule", [overwrite: true])
    }
}

String thirdPartyServiceStatusHtml(String value) {
    String normalised = (value ?: "unknown").toString().toLowerCase()
    if (normalised == "on") return "<span style='color:green;font-weight:bold;'>Present</span>"
    if (normalised == "off") return "<span style='color:red;font-weight:bold;'>Not Present</span>"
    return html(value ?: "unknown")
}

String presenceStatusHtml(String value) {
    String normalised = (value ?: "unknown").toString().toLowerCase()
    if (normalised == "present") return "<span style='color:green;font-weight:bold;'>present</span>"
    if (normalised == "not present") return "<span style='color:red;font-weight:bold;'>not present</span>"
    return html(value ?: "unknown")
}

String ipStatusSummaryHtml(String ip, Map row) {
    String resultText = (row?.lastResult ?: "not checked").toString()
    if (row?.lastReachable == true) return "<span style='color:green;font-weight:bold;'>reachable</span>"
    if (resultText == "unreachable") return "<span style='color:red;font-weight:bold;'>unreachable</span>"
    return html(resultText)
}

String mobileFieldHtml(String label, String rawValue) {
    return "<div class='pm-field'><div class='pm-label'>${html(label)}</div><div class='pm-value'>${rawValue ?: ''}</div></div>"
}

String rowHtmlRawValue(String k, String rawValue) {
    return "<tr><td class='pm-kv-label'>${html(k)}</td><td>${rawValue ?: ''}</td></tr>"
}

String rowHtml(String k, String v) {
    return "<tr><td class='pm-kv-label'>${html(k)}</td><td>${html(v)}</td></tr>"
}

String headerRow(List cols) {
    return headerRowFixed(cols, [])
}

String dataRow(List cols) {
    return dataRowFixed(cols, [])
}

String headerRowFixed(List cols, List widths) {
    String out = "<tr>"
    for (int i = 0; i < cols.size(); i++) {
        String widthStyle = (widths && widths.size() > i && widths[i]) ? ";width:${widths[i]}" : ""
        out += "<th style='border:1px solid #ddd;padding:4px;text-align:left;vertical-align:top${widthStyle}'>${html(cols[i])}</th>"
    }
    out += "</tr>"
    return out
}

String dataRowFixed(List cols, List widths) {
    String out = "<tr>"
    for (int i = 0; i < cols.size(); i++) {
        String widthStyle = (widths && widths.size() > i && widths[i]) ? ";width:${widths[i]}" : ""
        out += "<td style='border:1px solid #ddd;padding:4px;vertical-align:top${widthStyle}'>${cols[i] == null ? '' : cols[i]}</td>"
    }
    out += "</tr>"
    return out
}

// dedupeKey identifies the reporting entity (e.g. "person2", a third-party device
// key) behind a row. Two different entities that happen to render identical
// type+message text (for example two people sharing a display name) must not
// suppress each other's real Home/Departed transition, so the adjacent-duplicate
// check below also requires the dedupeKey to match. Callers that do not pass one
// keep the original text-only behaviour.
//
// 5.3.0: rows are stored in state.historyLog as compact strings (see
// encodeHistoryRow()) rather than maps; the stored rows and the dedupe rule are the same.
// Hub cost: reads the newest row only (decodes one string) and writes the capped list
// back into the already-loaded state. Called only when a reportable status changes,
// not on every evaluation.
void addHistory(String type, String message, String dedupeKey = null) {
    String safeType = safeMessage(type)
    String safeMsg = safeMessage(message)
    if (!isReportableHistoryRow([type: safeType, message: safeMsg])) return
    // A button can add a row before the first evaluation after an upgrade; convert the
    // old history first so it is not skipped by the migration's historyLog check.
    migrateStateStore()

    String key = historyKeyText((dedupeKey?.toString()?.trim()) ? safeMessage(dedupeKey.toString()) : safeMsg)

    List history = (state.historyLog ?: []) as List
    Map latest = history ? decodeHistoryRow(history[0]) : [:]
    String latestKey = (latest.dedupeKey ?: "").toString()
    if ((latest.type ?: "") == safeType && (latest.message ?: "") == safeMsg && latestKey == key) return

    history.add(0, encodeHistoryRow(now(), safeType, safeMsg, key))
    state.historyLog = history.take(historyLimitValue())
}

// ---------------- Compact history rows (5.3.0) ----------------
// The Activity Report history was the bulk of the app's state: up to 500 rows of
// [time, timeMs, type, message, dedupeKey] maps, about 125 bytes each. Each row is now
// one string, "<timeMs>|<type code>|<dedupe key>|<message>", about 45 bytes. The
// display time is formatted from timeMs with the same format and time zone timestamp()
// used to write it; the dedupe key is left blank when it equals the message, which is
// what addHistory() uses when no key is given. Messages never contain line breaks
// (safeMessage()), and the message is the last field, so a "|" inside it is safe.

Map historyTypeCodes() {
    return [
        "initialised": "i", "person": "p", "user status": "u", "home status": "h",
        "manual override": "m", "third party status": "t", "guest mode": "g"
    ]
}

Map historyTypeNames() {
    Map names = [:]
    historyTypeCodes().each { k, v -> names[v] = k }
    return names
}

// Dedupe keys are compared after this, on both the stored and the incoming side, so
// a "|" in a device name cannot break the row format.
String historyKeyText(String key) {
    return (key ?: "").toString().replace("|", "/")
}

String encodeHistoryRow(Long timeMs, String type, String message, String dedupeKey) {
    String typeText = (type ?: "").toString()
    String code = (historyTypeCodes()[typeText] ?: typeText.replace("|", "/")).toString()
    String msg = (message ?: "").toString()
    String key = historyKeyText(dedupeKey)
    if (key == historyKeyText(msg)) key = ""
    return "${timeMs != null ? timeMs : ''}|${code}|${key}|${msg}".toString()
}

// Returns the row as the map shape the reports have always used.
Map decodeHistoryRow(Object raw) {
    if (raw instanceof Map) return raw as Map
    String text = (raw ?: "").toString()
    String[] parts = text.split("\\|", 4)
    if (parts.length < 4) return [:]
    Long ms = null
    try { ms = parts[0] ? Long.parseLong(parts[0]) : null } catch (Throwable ignored) { ms = null }
    String type = (historyTypeNames()[parts[1]] ?: parts[1]).toString()
    String message = parts[3]
    String key = parts[2] ?: historyKeyText(message)
    return [time: formatEpochMs(ms), timeMs: ms, type: type, message: message, dedupeKey: key]
}

// Hub cost: decodes every stored row; used only when a report page renders.
List<Map> historyRows() {
    migrateStateStore()
    return ((state.historyLog ?: []) as List).collect { decodeHistoryRow(it) }.findAll { it }
}

List reportableHistoryRows(List history) {
    List rows = ((history ?: []) as List).findAll { row -> isReportableHistoryRow(row as Map) }
    List clean = []
    rows.each { Map row ->
        Map prior = clean ? (clean[-1] as Map) : [:]
        String rowKey = "${row.type}|${row.message}"
        String priorKey = prior ? "${prior.type}|${prior.message}" : ""
        if (rowKey != priorKey) clean << row
    }
    return clean
}

Boolean isReportableHistoryRow(Map row) {
    String type = (row?.type ?: "").toString().toLowerCase()
    String message = (row?.message ?: "").toString()

    if (type == "initialised") return message == "Presence Manager initialised"
    if (type == "person") {
        return message.startsWith("User created:") ||
               message.startsWith("User edited:") ||
               message.startsWith("User deleted:")
    }
    if (type == "user status") return message.endsWith(": Home") || message.endsWith(": Departed")
    if (type == "home status") return message == "Overall home status: Home" ||
                                      message == "Overall home status: Departed" ||
                                      message.startsWith("Overall away blocked:")
    if (type == "manual override") {
        return message.startsWith("Force Home override") ||
               message.startsWith("Force Away override") ||
               message.startsWith("Force override removed") ||
               message.startsWith("Remove Force pressed")
    }
    if (type == "third party status") return message.endsWith(": Home") || message.endsWith(": Departed")
    if (type == "guest mode") {
        return message.startsWith("Guest Mode started") ||
               message.startsWith("Guest Mode ended")
    }
    return false
}

String historyTypeLabel(String type) {
    String normalised = (type ?: "").toString().toLowerCase()
    if (normalised == "initialised") return "System"
    if (normalised == "person") return "User Config"
    if (normalised == "user status") return "User Status"
    if (normalised == "manual override") return "Manual Override"
    if (normalised == "home status") return "Home Status"
    if (normalised == "third party status") return "Third Party"
    if (normalised == "guest mode") return "Guest Mode"
    return html(type ?: "")
}

// Clearing history wipes the one thing the Presence Report relies on to know how
// long a currently-Home person has been home: their last logged "Home" transition.
// If nothing changes their status afterward, recordUserStatusChanges() never logs
// anything new for them (it only fires on an actual change), so the report would
// show 00:00 for them indefinitely. Re-seed a fresh "Home" anchor immediately for
// everyone currently Home so the report has something to build on going forward.
void clearHistory() {
    migrateStateStore()
    state.historyLog = []
    Map snapshot = (state.personStatusSnapshot ?: [:]) as Map
    personProfiles().each { Map p ->
        String key = "person${p.index}"
        def entry = snapshot[key]
        String status = (entry instanceof Map) ? (entry.status ?: entry.reportedStatus ?: "").toString() : ""
        if (status == "Home") addHistory("user status", "${p.name}: Home", key)
    }
}

Integer historyLimitValue() {
    try { return Math.max(5, Math.min(500, (historyLimit ?: 500) as Integer)) } catch (Throwable ignored) { return 500 }
}

// ---------------- Notification and utility ----------------

void notifyOverallStatusChange(String occupancyState, Boolean forceNotify = false, Boolean stateChanged = false) {
    // Parameter renamed from "state" in 5.3.0: it shadowed the app's state map,
    // which this function now reads and writes in place of atomicState.
    String normalised = (occupancyState ?: "").toString().toLowerCase()
    if (!(normalised in ["occupied", "empty"])) return

    String override = manualOverrideValue()
    Boolean forced = (override == normalised)
    String notificationKey = "${normalised}:${forced ? 'forced' : 'normal'}"
    String lastKey = (state.lastNotifiedOverallState ?: "").toString()
    Boolean notificationStateChanged = lastKey != notificationKey

    if (!forceNotify && !stateChanged && !notificationStateChanged) {
        logDebug("Overall status notification not sent because committed state and notification state are unchanged: ${normalised}")
        return
    }

    String message = occupancyNotificationText(normalised)
    Integer sentCount = notifyAll(message)

    if (sentCount > 0) {
        state.lastNotifiedOverallState = notificationKey
        state.lastNotificationText = message
        state.lastNotificationTime = timestamp()
        logInfo("Overall status notification sent: ${message} to ${sentCount} device(s)")
    } else {
        logWarn("Overall status changed to ${normalised}, but no notification device accepted the message '${message}'. Check Notification Configuration and use Test Notification.")
    }
}

String occupancyNotificationText(String occupancyState) {
    String value = (occupancyState ?: "").toString().toLowerCase()
    String override = manualOverrideValue()
    Boolean forced = (override == value)
    if (value == "occupied") return forced ? "Occupied (Forced)" : "Occupied"
    if (value == "empty") return forced ? "Departed (Forced)" : "Departed"
    return value
}

String guestModeOnNotificationText() {
    String untilText = (state.guestModeUntilText ?: "").toString()
    if (untilText) return "Guest Mode on until ${untilText}"
    Long until = (state.guestModeUntil ?: 0L) as Long
    if (until && until > 0L) return "Guest Mode on until ${formatEpochMs(until)}"
    return "Guest Mode on until planned time"
}

void sendTestNotification() {
    String msg = "Presence Manager test notification"
    Integer sentCount = notifyAll(msg)
    if (sentCount > 0) {
        state.lastNotificationText = msg
        state.lastNotificationTime = timestamp()
        logInfo("Test notification sent to ${sentCount} device(s)")
    } else {
        logWarn("Test notification was triggered, but no notification device accepted it. Check the selected Notification devices.")
    }
}

// Hub cost: in-memory writes of the notification diagnostics (were 7 atomicState writes).
Integer notifyAll(String message) {
    String msg = safeMessage(message)
    List devices = asList(notificationDevices).findAll { it }
    Integer sentCount = 0
    List failures = []

    state.lastNotificationAttemptText = msg
    state.lastNotificationAttemptTime = timestamp()
    state.lastNotificationAttemptDevices = devices.size()
    state.lastNotificationAcceptedCount = 0
    state.lastNotificationFailure = ""

    if (!devices) {
        state.lastNotificationFailure = "No notification devices selected"
        logWarn("Notification requested but no notification devices are selected: ${msg}")
        return 0
    }

    devices.each { dev ->
        try {
            dev.deviceNotification(msg)
            sentCount++
        } catch (Throwable t) {
            String failure = "${dev?.displayName ?: 'unknown device'}: ${safeMessage(t.message)}"
            failures << failure
            logWarn("Notification failed for ${failure}")
        }
    }

    state.lastNotificationAcceptedCount = sentCount
    state.lastNotificationFailure = failures.join(" | ").take(300)
    return sentCount
}

String notificationDeviceSummaryText() {
    List devices = asList(notificationDevices).findAll { it }
    if (!devices) return "none selected"
    return "${devices.size()} selected: " + devices.collect { it?.displayName ?: "unnamed device" }.join(", ")
}

String safeCurrentValue(dev, String attr) {
    try { return (dev?.currentValue(attr) ?: "").toString() } catch (Throwable ignored) { return "" }
}

String timestamp() {
    try { return new Date().format("yyyy-MM-dd HH:mm:ss", location.timeZone) } catch (Throwable ignored) { return new Date().toString() }
}

String formatEpochMs(Long ms) {
    if (!ms) return ""
    try { return new Date(ms).format("yyyy-MM-dd HH:mm:ss", location.timeZone) } catch (Throwable ignored) { return new Date(ms).toString() }
}

String formatEpochMsShort(Long ms) {
    if (!ms) return ""
    try { return new Date(ms).format("HH:mm dd/MMM/yy", location.timeZone) } catch (Throwable ignored) { return new Date(ms).toString() }
}

String safeMessage(String value) {
    return (value ?: "").toString().replaceAll("[\r\n\t]", " ").take(300)
}

String html(value) {
    return (value ?: "").toString()
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
}

void logDebug(String msg) {
    if (debugLogging) log.debug msg
}

void logInfo(String msg) {
    log.info msg
}

void logWarn(String msg) {
    log.warn msg
}
