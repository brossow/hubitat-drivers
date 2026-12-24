/**
 * Holmes Wemo Heater — Hubitat driver
 *
 * Copyright 2026 brossow
 * SPDX-License-Identifier: Apache-2.0
 *
 * Local control of Holmes space heaters with built-in Wemo (the HRH7404 and others that
 * call themselves "HeaterA"), over the heater's own UPnP interface on your network. No
 * Belkin or Wemo cloud is involved: Belkin ended Wemo support in January 2026, but the
 * heater still answers on the LAN.
 *
 * How the heater talks (all of it read from the heater itself: setup.xml, its service
 * descriptions and GetAttributeList, then confirmed against a real HRH7404):
 *   - SOAP on port 49153 (sometimes 49152–49155), service urn:Belkin:service:deviceevent:1
 *   - GetAttributes / SetAttributes carry an XML-escaped list of <attribute><name/><value/>
 *   - Mode 0 Off · 1 FrostProtect · 2 High · 3 Low · 4 EcoSmart
 *   - Temperature (room), SetTemperature (60–85 °F in heating modes, whole degrees), TimeRemaining (minutes)
 *   - TempUnit 1 = °F, 0 = °C
 *   - Frost Protect forces the setpoint to 40 °F and leaves it there afterwards
 *   - Writing TimeRemaining starts the heater's own auto-off timer; writing 0 doesn't
 *     cancel it, but switching the heater off does
 *   - GENA events push changes to the hub. They come from /upnp/event/basicevent1 as an
 *     attributeList; deviceevent1 accepts a subscription but never sends a change
 *
 * The catch: when the heater turns off (Mode 0, its own timer running out, or its power
 * button), it seems to run a cool-down of about a minute, then shuts down, Wi-Fi and all.
 * Nothing on the network can turn it back on; only its power button can. So by default
 * this driver's Off is Frost Protect, which keeps the heater reachable. Really off has
 * to be chosen, and confirmed, in Preferences. The driver's auto-off timer runs on the
 * hub and ends in that same Off; it never uses the heater's own timer.
 *
 * Schedules made in the Wemo app are stored in the heater and keep running with the app gone
 * and with no hub at all. The driver shows them (storedSchedules) and can set or delete them:
 *   - urn:Belkin:service:rules:1 GetRules needs a ruleList argument; without one the heater
 *     says "RuleList is Empty!" even when it isn't
 *   - SetRules adds a rule or replaces the one with the same id; a rule with only an id deletes it
 */

import groovy.transform.Field
import groovy.json.JsonOutput

@Field static final String VERSION = "0.2.0"
@Field static final List   PORTS = [49153, 49152, 49154, 49155]   // the heater picks one when it starts
@Field static final Map    MODE_NAMES = [0: "off", 1: "frostProtect", 2: "high", 3: "low", 4: "ecoSmart"]
@Field static final List   HEAT_MODES = ["high", "low", "ecoSmart"]   // what "on" can mean
@Field static final int    MIN_F = 40          // Frost Protect's fixed setpoint
@Field static final int    HEAT_MIN_F = 60     // the lowest setpoint the heater takes in a heating mode (it quietly raises lower ones)
@Field static final int    MAX_F = 85
@Field static final int    FROST_F = 40          // Frost Protect's fixed setpoint
@Field static final int    MAX_TIMER_MIN = 1440  // a day
@Field static final int    TIMEOUT_S = 5
@Field static final int    SUB_SECS = 1800       // event subscription length we ask for
@Field static final String EVENT_PATH = "/upnp/event/basicevent1"   // where changes are sent from
@Field static final int    OFFLINE_AFTER = 2     // failed polls in a row before "offline"
@Field static final int    STEP_GAP_MS = 1000    // between SetAttributes steps: the heater drops one sent right after another
// Health per device, shared by the replies that arrive together, so "back online" is logged once
@Field static final java.util.concurrent.ConcurrentHashMap HEALTH = new java.util.concurrent.ConcurrentHashMap()
@Field static final int    SIGNAL_EVERY_MS = 30 * 60 * 1000
@Field static final int    RULES_EVERY_MS = 30 * 60 * 1000   // how often schedules stored in the heater are read again
@Field static final String RULES_NS = "http://www.belkin.com/2014/wemo/rulestng"
@Field static final List   DAYS = ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"]
@Field static final long   OWN_CHANGE_MS = 2 * 60 * 1000   // a mode change this soon after we set one is ours
@Field static final int    TEMP_SETTLE_S = 300   // a 1 °F change in room temperature is reported once it has held this long
@Field static final int    TEMP_JUMP_F = 3       // a change this big is reported at once (the heater steps 2 °F at a time)
// Overheat protection: see evaluateOverheat()
@Field static final int    DEFAULT_LIMIT_F = 87  // leaves the heater's own 85 °F maximum setpoint alone
@Field static final int    HEADROOM_F = 2        // the setpoint stays this far below the room limit
@Field static final int    LOWER_BY_F = 2        // stage 1 lowers the setpoint this much more
@Field static final long   STAGE1_WAIT_MS = 30 * 60 * 1000
@Field static final int    TRIPS_FOR_STAGE2 = 3
@Field static final long   TRIP_WINDOW_MS = 24 * 60 * 60 * 1000
@Field static final int    EMERGENCY_OVER_F = 3
@Field static final long   STAGE2_WAIT_MS = 60 * 60 * 1000
@Field static final List   OVERHEAT_STAGES = ["normal", "setpointLowered", "frostProtect", "emergency"]

metadata {
    definition(
        name:      "Holmes Wemo Heater",
        namespace: "brossow",
        author:    "brossow",
        importUrl: "https://raw.githubusercontent.com/brossow/hubitat-drivers/main/holmes-wemo-heater/holmes-wemo-heater.groovy",
        singleThreaded: true   // replies and commands must not overwrite each other's state
    ) {
        capability "Actuator"
        capability "Sensor"
        capability "Switch"                  // on = the heating mode chosen in Preferences; off = what Off does (Preferences)
        capability "TemperatureMeasurement"  // room temperature, from the heater's own sensor
        capability "Thermostat"              // modes off and heat; heatingSetpoint is the heater's setpoint
        capability "Refresh"
        capability "Initialize"

        attribute "heaterMode",    "enum", ["off", "frostProtect", "high", "low", "ecoSmart"]
        attribute "heaterTimer",   "number"   // minutes left on a timer set with the heater's own buttons; 0 = none. It ends in a real off.
        attribute "timeRemaining", "number"   // minutes until an auto-off timer ends (the driver's or the heater's own); 0 = none
        attribute "healthStatus",  "enum", ["online", "offline"]
        attribute "overheatProtection", "enum", ["normal", "setpointLowered", "frostProtect", "emergency"]
        attribute "resumedInFrostProtect", "enum", ["true", "false"]   // came back from an outage or restart in Frost Protect when it had been heating
        attribute "runMode", "enum", ["on", "off"]   // on = the heater is in continuous Run (panel pressed past 85 °F), as it reports
        attribute "signalStrength", "number"  // Wi-Fi signal as the heater reports it (0–100)
        attribute "storedSchedules", "string"   // schedules kept in the heater itself, which run without Hubitat; "none" when there are none
        attribute "driverVersion", "string"

        // No "off" here on purpose: Off (the Switch/Thermostat command) is the one way to switch
        // off, and it's Frost Protect unless Really off is chosen and confirmed in Preferences
        command "setHeaterMode", [[name: "mode*", type: "ENUM", constraints: ["frostProtect", "high", "low", "ecoSmart"],
                                   description: "Frost Protect holds the room at 40 °F; EcoSmart lets the heater choose High or Low. To switch off, use Off."]]
        command "setAutoOffTimer", [[name: "minutes*", type: "NUMBER", description: "After this many minutes (1–1440), do what Off does (see Preferences). Turns the heater on if it's off."]]
        command "cancelAutoOffTimer"
        command "setStoredSchedule", [
            [name: "start*", type: "STRING", description: "<b>STORED IN THE HEATER: it runs EVEN WITHOUT HUBITAT</b>, every week until you delete it, and Hubitat's rules and modes can't stop it from starting. For most schedules, use a Hubitat rule instead. Start time, such as 21:30 or 9:30 PM"],
            [name: "end*", type: "STRING", description: "End time, such as 7:00 or 7:00 AM. The heater then goes to Frost Protect."],
            [name: "mode*", type: "ENUM", constraints: ["high", "low", "ecoSmart"]],
            [name: "setpoint*", type: "NUMBER", description: "Heating setpoint, in your hub's units"],
            [name: "days", type: "STRING", description: "Such as mon,tue,fri or weekdays or weekends. Blank means every day."],
            [name: "name", type: "STRING", description: "Blank means Heat. Using a stored schedule's name replaces that schedule."]]
        command "deleteStoredSchedule", [[name: "name*", type: "STRING", description: "The name of a schedule stored in the heater (see storedSchedules), or all"]]
    }

    preferences {
        input "ipAddress", "text", title: "Heater IP address", description: "Give the heater a fixed address (DHCP reservation) in your router", required: true
        input "port", "number", title: "Port (leave blank to find it)", description: "Usually 49153; the heater can move between 49152 and 49155", required: false
        input "offAction", "enum", title: "What Off does",
              description: "A heater that's really off also turns off its Wi-Fi. Then nothing can turn it back on except its power button.",
              options: ["frostProtect": "Frost Protect: stays on Wi-Fi and keeps the room above 40 °F (recommended)",
                        "off": "Really off: the heater drops off Wi-Fi until someone presses its power button"],
              defaultValue: "frostProtect"
        if (settings?.offAction == "off") {
            input "offConfirmed", "bool", defaultValue: false,
                  title: "<b>I understand:</b> anything in Hubitat that turns this heater off (a rule, a dashboard, voice control, the timer) " +
                         "will leave it unreachable until someone presses its power button. Until this is on, Off still uses Frost Protect."
        }
        input "maxRoomTemp", "decimal", title: "Highest room temperature allowed",
              description: "In your hub's units. Blank means 87 °F (30.5 °C). The setpoint is kept 2 °F (about 1 °C) below this. " +
                           "If the room still goes over it, the driver lowers the setpoint, then switches to Frost Protect, then raises an emergency.",
              required: false
        input "emergencyOff", "bool", defaultValue: false,
              title: "Emergency off: really turn the heater off if the room keeps getting hotter even in Frost Protect"
        if (settings?.emergencyOff) {
            input "emergencyOffConfirmed", "bool", defaultValue: false,
                  title: "<b>I understand:</b> an emergency off leaves the heater unreachable until someone presses its power button. " +
                         "On a hot day, weather alone could set it off if the heater was left heating. Until this is on, an emergency only raises the alert."
        }
        input "onMode", "enum", title: "Switching on (or heat mode) uses",
              options: ["last": "The last heating mode used", "high": "High", "low": "Low", "ecoSmart": "EcoSmart"], defaultValue: "last"
        input "pollMinutes", "enum", title: "Check the heater every",
              options: ["1": "1 minute", "5": "5 minutes", "10": "10 minutes", "15": "15 minutes", "30": "30 minutes"], defaultValue: "5"
        input "useEvents", "bool", title: "Live updates (the heater tells the hub about changes as they happen)", defaultValue: true
        input "logEnable", "bool", title: "Debug logging (turns itself off after 30 minutes)", defaultValue: false
        input "txtEnable", "bool", title: "Description text logging", defaultValue: true
    }
}

// ── Lifecycle ─────────────────────────────────────────────────────────────

def installed() {
    initialize()
}

def updated() {
    log.info "${device.displayName}: preferences saved (driver ${VERSION})"
    unschedule()
    if (logEnable) runIn(1800, "logsOff")
    if (!useEventsOn()) unsubscribe()
    if (limitF() - HEADROOM_F < HEAT_MIN_F) {
        log.warn "${device.displayName}: a room limit of ${fmt(limitF())} is too low to keep the setpoint under it: the heater's lowest " +
                 "heating setpoint is ${fmt(HEAT_MIN_F)}. Heating modes will hold ${fmt(HEAT_MIN_F)}, and overheat protection switches to Frost Protect if the room goes over the limit."
    }
    if (!settings.emergencyOff && settings.emergencyOffConfirmed) device.updateSetting("emergencyOffConfirmed", [value: "false", type: "bool"])
    if (settings.offAction != "off" && settings.offConfirmed) {
        // Going back to Frost Protect withdraws the confirmation; choosing Really off again asks again
        device.updateSetting("offConfirmed", [value: "false", type: "bool"])
    } else if (settings.offAction == "off" && !settings.offConfirmed) {
        log.warn "${device.displayName}: Off still uses Frost Protect. To have Off really turn the heater off, tick the confirmation under \"What Off does\" and save again."
    } else if (reallyOff()) {
        log.warn "${device.displayName}: Off now turns the heater fully off. It will drop off Wi-Fi each time, until someone presses its power button."
    }
    // Saving starts fresh: commands still waiting from an earlier outage are dropped, not sent now
    if (state.missed) {
        log.info "${device.displayName}: dropped commands the heater missed earlier (${state.missed})"
        state.remove("missed")
    }
    initialize()
}

def initialize() {
    sendIfChanged("driverVersion", VERSION)
    sendIfChanged("supportedThermostatModes", JsonOutput.toJson(["off", "heat"]))
    sendIfChanged("supportedThermostatFanModes", JsonOutput.toJson(["auto"]))
    sendIfChanged("thermostatFanMode", "auto")
    sendIfChanged("overheatProtection", OVERHEAT_STAGES[(state.ohStage ?: 0) as int])
    state.failures = 0
    state.queue = []
    if (!ip()) {
        log.warn "${device.displayName}: set the heater's IP address in Preferences"
        setHealth("offline")
        return
    }
    // Start at the usual port; a refused connection moves on to the next
    state.port = settings.port ? settings.port as int : PORTS[0]
    setNetworkId()
    // runEveryNMinutes, not schedule(): the Thermostat capability's setSchedule makes
    // `schedule` a write-only property in this script. Its own handler, so a runIn(…, "poll")
    // refresh can't overwrite the periodic job.
    switch ((settings.pollMinutes ?: "5") as String) {
        case "1":  runEvery1Minute("pollTick"); break
        case "10": runEvery10Minutes("pollTick"); break
        case "15": runEvery15Minutes("pollTick"); break
        case "30": runEvery30Minutes("pollTick"); break
        default:   runEvery5Minutes("pollTick")
    }
    refresh()
    resumeTimer()
    if (useEventsOn()) {
        state.remove("sid")
        runIn(5, "subscribe")
    }
}

// The heater forgets the hub's live-update subscription when it restarts (a power cut, or
// its Wi-Fi turned off and on), so each regular check also renews it. A heater that has
// restarted refuses the renewal, and the driver subscribes again (see subscribeResponse).
def pollTick() {
    poll()
    if (useEventsOn()) runIn(3, "subscribe")
}

def uninstalled() {
    unschedule()
    unsubscribe()
}

def logsOff() {
    log.info "${device.displayName}: debug logging turned off"
    device.updateSetting("logEnable", [value: "false", type: "bool"])
}

// ── Commands ──────────────────────────────────────────────────────────────

def refresh() {
    soap("deviceinfo", "GetInformation")
    soap("deviceevent", "GetAttributes")
    soap("basicevent", "GetSignalStrength")
    readSchedules()
}

def poll() {
    soap("deviceevent", "GetAttributes")
    if (now() - ((state.rulesAt ?: 0L) as long) > RULES_EVERY_MS) readSchedules()
    if (now() - ((state.signalAt ?: 0L) as long) > SIGNAL_EVERY_MS) soap("basicevent", "GetSignalStrength")
}

def on()   { setHeaterMode(onModeName()) }
def heat() { setHeaterMode(onModeName()) }
def off()  { setHeaterMode("off") }

def setThermostatMode(mode) {
    switch (mode?.toString()) {
        case "off":  off(); break
        case "heat": heat(); break
        default:     log.warn "${device.displayName}: thermostat mode '${mode}' isn't something this heater can do (it does off and heat)"
    }
}

def auto()          { notSupported("auto mode") }
def cool()          { notSupported("cooling") }
def emergencyHeat() { notSupported("emergency heat") }
def fanAuto()       { }   // there's no separate fan to control
def fanOn()         { notSupported("fan-only mode") }
def fanCirculate()  { notSupported("fan circulation") }
def setThermostatFanMode(mode) { if (mode?.toString() != "auto") notSupported("fan mode '${mode}'") }
def setCoolingSetpoint(temp)   { notSupported("a cooling setpoint") }
def setSchedule(schedule)      { notSupported("thermostat schedules (use Rule Machine or Thermostat Scheduler; or see Set Stored Schedule)") }

def setHeaterMode(mode) {
    String m = mode?.toString()
    Integer code = MODE_NAMES.find { k, v -> v == m }?.key
    if (code == null) {
        log.warn "${device.displayName}: unknown heater mode '${mode}' (frostProtect, high, low, ecoSmart; or use Off)"
        return
    }
    if (m == "off" && !reallyOff()) {
        logInfo "Off uses Frost Protect, so the heater stays reachable (see \"What Off does\" in Preferences)"
        m = "frostProtect"
        code = modeCode(m)
    } else if (m == "off") {
        log.warn "${device.displayName}: turning the heater fully off. It will drop off Wi-Fi until someone presses its power button."
    }
    logDebug "setHeaterMode ${m}"
    if (m in HEAT_MODES) resetOverheat("heating was turned back on")
    List steps = [[Mode: code]]
    // Leaving Frost Protect leaves the setpoint at 40 °F; put back the one in use before
    if (m in HEAT_MODES && currentHeaterMode() == "frostProtect" && state.comfortF) steps << [SetTemperature: Math.min(state.comfortF as int, maxSetF())]
    queueSet(steps)
}

def setHeatingSetpoint(temp) {
    if (temp == null) return
    BigDecimal f = toF(temp as BigDecimal)
    int want = f.setScale(0, BigDecimal.ROUND_HALF_UP) as int
    int top = maxSetF()
    int clamped = Math.max(HEAT_MIN_F, Math.min(top, want))
    if (clamped != want) {
        String why = top < MAX_F && want > top ?
            "setpoint ${fmt(want)} is above what your room limit allows; set to ${fmt(clamped)}. To allow higher, raise Highest room temperature allowed in Preferences." :
            "the heater's heating setpoints run ${fmt(HEAT_MIN_F)}–${fmt(MAX_F)}; using ${fmt(clamped)}. For less heat than that, use Off (Frost Protect holds ${fmt(MIN_F)})."
        log.warn "${device.displayName}: ${why}"
    }
    state.comfortF = clamped
    if (currentHeaterMode() == "frostProtect") {
        // Frost Protect has its own fixed setpoint; this one applies when a heating mode is chosen
        logInfo "setpoint ${fmt(clamped)} saved for when the heater leaves Frost Protect"
        return
    }
    queueSet([[SetTemperature: clamped]])
}

// The auto-off timer runs on the hub, not in the heater: when the heater's own timer runs
// out, the heater turns fully off and its Wi-Fi with it. This one ends in Off as chosen
// in Preferences (Frost Protect unless Really off is confirmed).
def setAutoOffTimer(minutes) {
    int m = (minutes ?: 0) as int
    if (m < 1 || m > MAX_TIMER_MIN) {
        log.warn "${device.displayName}: the timer takes 1–${MAX_TIMER_MIN} minutes"
        return
    }
    if (currentHeaterMode() == null || currentHeaterMode() in offModes()) on()
    state.timerEndsAt = now() + m * 60000L
    runIn(m * 60, "timerDone")
    runEvery1Minute("timerTick")
    logInfo "auto-off timer set: ${reallyOff() ? 'off' : 'Frost Protect'} in ${m} min"
    showTimeRemaining()
}

def cancelAutoOffTimer() {
    if (state.timerEndsAt) {
        stopTimer()
        logInfo "auto-off timer cancelled"
        showTimeRemaining()
    }
    int theirs = (state.heaterTimer ?: 0) as int
    if (theirs > 0) {
        log.warn "${device.displayName}: a timer set on the heater itself has ${theirs} min left. The heater ignores remote " +
                 "requests to cancel it, so cancel it with the heater's own buttons."
    }
}

def timerTick() {
    if (!state.timerEndsAt) { unschedule("timerTick"); return }
    if (now() >= (state.timerEndsAt as long)) { timerDone(); return }
    showTimeRemaining()
}

def timerDone() {
    if (!state.timerEndsAt) return
    stopTimer()
    logInfo "auto-off timer finished"
    off()
    showTimeRemaining()
}

private void stopTimer() {
    state.remove("timerEndsAt")
    unschedule("timerDone")
    unschedule("timerTick")
}

// After Save Preferences or a hub restart (which clear or may miss the schedule)
private void resumeTimer() {
    if (!state.timerEndsAt) return
    long left = (state.timerEndsAt as long) - now()
    if (left <= 0) { timerDone(); return }
    runIn(Math.max(1L, (left / 1000L) as long), "timerDone")
    runEvery1Minute("timerTick")
}

private int driverTimerMinutes() {
    if (!state.timerEndsAt) return 0
    long left = (state.timerEndsAt as long) - now()
    left > 0 ? ((left + 59999L).intdiv(60000L) as int) : 0
}

// The sooner of the driver's timer and one set on the heater itself
private void showTimeRemaining() {
    List running = [driverTimerMinutes(), (state.heaterTimer ?: 0) as int].findAll { it > 0 }
    int left = running ? running.min() : 0
    sendIfChanged("timeRemaining", left, left ? "turns off in ${left} min" : "no auto-off timer", "min")
}

private void notSupported(String what) {
    log.warn "${device.displayName}: this heater doesn't do ${what}"
}

// ── Schedules stored in the heater ────────────────────────────────────────
//
// These run in the heater, on its own clock, whether or not the hub is there.

private void readSchedules(Map extra = [:]) { soap("rules", "GetRules", "<ruleList>all</ruleList>", extra) }

def setStoredSchedule(start, end, mode, setpoint, days = null, name = null) {
    Integer from = secondsOfDay(start), to = secondsOfDay(end)
    List on = daysFrom(days)
    String m = HEAT_MODES.find { it.equalsIgnoreCase(mode?.toString()?.trim()) }
    String label = (name?.toString() ?: "").replaceAll(/[^A-Za-z0-9 _-]/, "").trim().take(30) ?: "Heat"
    String problem = from == null ? "start time '${start}' isn't a time like 21:30 or 9:30 PM" :
        to == null ? "end time '${end}' isn't a time like 7:00 or 7:00 AM" :
        from == to ? "the start and end times are the same" :
        !on ? "days '${days}' aren't days like mon,tue,fri, weekdays or weekends" :
        !m ? "mode '${mode}' isn't high, low or ecoSmart" :
        !number(setpoint) ? "setpoint '${setpoint}' isn't a number" :
        label.equalsIgnoreCase("all") ? "a schedule can't be named all" :
        state.rules == null ? "the heater's stored schedules haven't been read yet; try again once the heater is online" : null
    if (problem) {
        log.warn "${device.displayName}: stored schedule not set: ${problem}"
        if (state.rules == null) readSchedules()
        return
    }
    int want = toF(number(setpoint)).setScale(0, BigDecimal.ROUND_HALF_UP) as int
    int setF = Math.max(HEAT_MIN_F, Math.min(maxSetF(), want))
    if (setF != want) log.warn "${device.displayName}: stored schedule setpoint ${fmt(want)} changed to ${fmt(setF)}, to stay within what the heater and your room limit allow"
    List known = state.rules as List
    String id = known.find { it.name.equalsIgnoreCase(label) }?.id
    for (int i = 1; !id; i++) if (!known.any { it.id == "hubitat${i}".toString() }) id = "hubitat${i}".toString()
    Closure action = { String wireMode, int f -> "<![CDATA[attribute.Mode='${wireMode}' attribute.SetTemperature=${toDevice(f)} ]]>" }
    String rule = "<rule><id>${id}</id><name>${label}</name><template>do</template><min_version>1</min_version><max_version>2</max_version>" +
        "<enabled>true</enabled><parameters><when-days>${on.join(',')}</when-days><when-time>${from}</when-time>" +
        "<when-duration>${(to - from + 86400) % 86400}</when-duration>" +
        "<action-start>${action(m.capitalize(), setF)}</action-start><action-done>${action('FrostProtect', FROST_F)}</action-done></parameters></rule>"
    int secs = (to - from + 86400) % 86400
    String clash = known.find { it.id != id && it.enabled && it.from != null && it.secs != null && tooClose(on, from, secs, it.days as List, it.from as int, it.secs as int) }?.name
    if (clash) {
        log.warn "${device.displayName}: stored schedules '${label}' and '${clash}' overlap or have no gap between them. When one ends the heater goes to " +
                 "Frost Protect, so the other may not heat. Leave a few minutes between them."
    }
    sendRules(rule, "saved", [id], label)
}

def deleteStoredSchedule(name) {
    String label = name?.toString()?.trim()
    if (!label) { log.warn "${device.displayName}: which stored schedule? Give its name, or all"; return }
    if (state.rules == null) {
        log.warn "${device.displayName}: the heater's stored schedules haven't been read yet; try again once the heater is online"
        readSchedules()
        return
    }
    List ids = (state.rules as List).findAll { label.equalsIgnoreCase("all") || it.name.equalsIgnoreCase(label) }*.id
    if (!ids) { log.warn "${device.displayName}: no schedule named '${label}' is stored in the heater (${device.currentValue('storedSchedules')})"; return }
    sendRules(ids.collect { "<rule><id>${it}</id></rule>" }.join(""), "deleted", ids, label)
}

private void sendRules(String rules, String what, List ids, String label) {
    soap("rules", "SetRules", "<ruleList>${xmlEscape("<rules xmlns=\"${RULES_NS}\">${rules}</rules>")}</ruleList>", [change: [what: what, ids: ids, label: label]])
}

// The heater can say a change worked when it didn't, so what it now holds is what counts
private void applySchedules(String text, Map change) {
    String t = unescape(text)
    if (!t.contains("<rules") && !t.contains("RuleList is Empty")) { logDebug "unexpected GetRules answer"; return }
    List found = (t =~ /(?s)<rule>(.*?)<\/rule>/).collect { all, body -> scheduleFrom(body) }
    boolean firstLook = state.rules == null
    List before = (state.rules ?: []) as List
    state.rules = found.collect { it.findAll { k, v -> k != "text" } }
    state.rulesAt = now()
    String shown = found ? found*.text.join("; ") : "none"
    sendIfChanged("storedSchedules", shown.size() > 1000 ? shown.take(999) + "…" : shown, "schedules stored in the heater: ${shown}")
    if (change) {
        boolean there = found.any { it.id in change.ids }
        if (there != (change.what == "saved")) log.warn "${device.displayName}: the stored schedule '${change.label}' was NOT ${change.what}. The heater now holds: ${shown}"
        else if (there) log.warn "${device.displayName}: stored in the heater: ${shown}. It runs even without Hubitat, until you use Delete Stored Schedule."
        else logInfo "stored schedule '${change.label}' deleted from the heater"
    } else if (found.any { f -> f.enabled && !before.any { it.id == f.id } }) {
        log.warn "${device.displayName}: the heater has its own stored schedule: ${shown}. It runs even without Hubitat" +
                 "${firstLook ? ' (probably left over from the Wemo app)' : ''}. To remove it, use Delete Stored Schedule."
    }
}

private Map scheduleFrom(String body) {
    String name = tag(body, "name") ?: tag(body, "id")
    boolean enabled = tag(body, "enabled") != "false"
    Integer from = tag(body, "when-time")?.isInteger() ? tag(body, "when-time") as int : null
    Integer secs = tag(body, "when-duration")?.isInteger() ? tag(body, "when-duration") as int : null
    List on = (tag(body, "when-days") ?: "").tokenize(", ")
    def act = body =~ /(?s)<action-start>.*?Mode='(\w+)'(?:.*?SetTemperature=([\d.]+))?.*?<\/action-start>/
    String does = act.find() ? act.group(1) + (act.group(2) ? " ${fmtDevice(act.group(2) as BigDecimal)}" : "") : "unknown action"
    String when = from == null ? "unknown time" : clockTime(from) + (secs != null ? "–${clockTime((from + secs) % 86400)}" : "")
    [id: tag(body, "id"), name: name, enabled: enabled, days: on, from: from, secs: secs,
     text: "${name}: ${daysText(on)} ${when}, ${does}${enabled ? '' : ' (disabled)'}".toString()]
}

// Whether two weekly schedules overlap, or one starts within two minutes of the other's end.
// (On a real heater, one that started in the minute another ended never heated.)
private static boolean tooClose(List days1, int from1, int secs1, List days2, int from2, int secs2) {
    int week = 7 * 86400
    days1.any { a -> days2.any { b ->
        int x = DAYS.indexOf(a) * 86400 + from1, y = DAYS.indexOf(b) * 86400 + from2
        [-week, 0, week].any { x < y + it + secs2 + 120 && y + it < x + secs1 + 120 }
    } }
}

private static String daysText(List on) {
    if (on.containsAll(DAYS)) return "every day"
    if (on.size() == 5 && on.containsAll(DAYS[0..4])) return "weekdays"
    if (on.size() == 2 && on.containsAll(DAYS[5..6])) return "weekends"
    on.collect { it.take(3).capitalize() }.join(" ")
}

// Days in week order from "mon, Tuesday", "weekdays", "weekends", "every day" or blank; null if any part isn't a day
private static List daysFrom(def days) {
    String t = days?.toString()?.trim()?.toLowerCase()
    if (!t || t in ["every day", "everyday", "daily", "all"]) return DAYS
    Set on = [] as Set
    for (String part in t.tokenize(", ")) {
        if (part in ["weekdays", "weekday"]) on.addAll(DAYS[0..4])
        else if (part in ["weekends", "weekend"]) on.addAll(DAYS[5..6])
        else {
            String day = part.size() >= 3 ? DAYS.find { it.startsWith(part) || part in [it.take(4), it.take(5)] } : null
            if (!day) return null
            on << day
        }
    }
    DAYS.findAll { it in on }
}

// Seconds after midnight from "21:30", "9:30 PM" or "9 pm"; null if it isn't a time
private static Integer secondsOfDay(def time) {
    def m = (time?.toString() ?: "") =~ /(?i)^\s*(\d{1,2})(?::(\d{2}))?\s*([ap])?\.?(?:m\.?)?\s*$/
    if (!m.find()) return null
    int h = m.group(1) as int, min = (m.group(2) ?: "0") as int
    String half = m.group(3)?.toLowerCase()
    if (!half && m.group(2) == null) return null   // "9" alone could be morning or evening
    if (min > 59 || (half ? !(h in 1..12) : h > 23)) return null
    if (half) h = h % 12 + (half == "p" ? 12 : 0)
    h * 3600 + min * 60
}

private static String clockTime(int secs) {
    int h = secs.intdiv(3600), min = secs.intdiv(60) % 60
    "${h % 12 ?: 12}:${min < 10 ? '0' : ''}${min} ${h < 12 ? 'AM' : 'PM'}"
}

// ── Talking to the heater ─────────────────────────────────────────────────

private String ip() { settings.ipAddress?.toString()?.trim() ?: null }

// SetAttributes, one at a time, in order: each step waits for the one before it to be answered
private void queueSet(List steps) {
    if (!ip()) { log.warn "${device.displayName}: set the heater's IP address in Preferences"; return }
    boolean idle = !(state.queue)
    state.queue = (state.queue ?: []) + steps
    if (idle) sendNext()
}

private void sendNext() {
    List q = state.queue ?: []
    if (!q) { runIn(2, "poll"); return }
    Map step = q[0]
    // Setpoints are kept in °F; a heater set to °C wants °C
    Map wire = step.collectEntries { k, v -> [k, k == "SetTemperature" ? toDevice(v as BigDecimal) : v] }
    String list = wire.collect { k, v -> "<attribute><name>${k}</name><value>${v}</value></attribute>" }.join("")
    soap("deviceevent", "SetAttributes", "<attributeList>${xmlEscape(list)}</attributeList>", [step: step])
}

private void soap(String service, String action, String args = "", Map extra = [:]) {
    if (!ip()) return
    int p = (state.port ?: PORTS[0]) as int
    String urn = "urn:Belkin:service:${service}:1"
    String body = '<?xml version="1.0" encoding="utf-8"?>' +
        '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">' +
        "<s:Body><u:${action} xmlns:u=\"${urn}\">${args}</u:${action}></s:Body></s:Envelope>"
    Map params = [uri: "http://${ip()}:${p}", path: "/upnp/control/${service}1",
                  headers: [SOAPACTION: "\"${urn}#${action}\"", Connection: "close"],
                  requestContentType: "text/xml", contentType: "text/xml", body: body, timeout: TIMEOUT_S]
    logDebug "→ ${action} ${extra.step ?: ''}"
    asynchttpPost("soapResponse", params, [service: service, action: action, args: args, port: p] + extra)
}

def soapResponse(resp, Map data) {
    String text = null
    int status = 0
    try {
        status = resp.status as int
        if (!resp.hasError()) text = resp.data?.toString()
    } catch (Exception e) {
        logDebug "${data.action} response unreadable: ${e.message}"
    }
    if (text == null) {
        // The hub reports a timeout or refused connection as 408; any other status is the heater answering "no"
        if (status && status != 408) refused(data, status)
        else failed(data, safeError(resp) ?: "no answer")
        return
    }
    succeeded()
    switch (data.action) {
        case "GetAttributes":
            boolean frostAfterRestart = applyAttributes(attributesFrom(text), "poll")
            catchUp(frostAfterRestart)
            break
        case "SetAttributes":
            List q = state.queue ?: []
            if (q) state.queue = q.drop(1)
            Map step = (data.step ?: [:]) as Map
            if (step.containsKey("Mode")) state.modeSetAt = now()
            // A newer command got through: what it set is no longer missed
            if (state.missed) {
                Map left = (state.missed as Map).findAll { k, v -> !step.containsKey(k) }
                if (left) state.missed = left else state.remove("missed")
            }
            if (state.queue) pauseExecution(STEP_GAP_MS)
            sendNext()
            break
        case "GetSignalStrength":
            String s = tag(text, "SignalStrength")
            if (s?.isInteger()) sendIfChanged("signalStrength", s as int, null, "%")
            state.signalAt = now()
            break
        case "GetRules":
            applySchedules(text, data.change as Map)
            break
        case "SetRules":
            readSchedules([change: data.change])
            break
        case "GetInformation":
            applyInformation(unescape(text))
            break
    }
}

// The heater answered but turned the request down. It's reachable, so this isn't kept for later.
private void refused(Map data, int status) {
    if (data.action == "SetAttributes") {
        log.warn "${device.displayName}: the heater refused ${data.step} (HTTP ${status})"
        state.queue = []
    } else if (data.change) {
        log.warn "${device.displayName}: the heater turned down the change to stored schedule '${data.change.label}' (HTTP ${status})"
    } else {
        logDebug "${data.action} refused: HTTP ${status}"
    }
}

private void failed(Map data, String why) {
    boolean closedPort = why?.toLowerCase()?.contains("refused")
    // A dropped request on an open port is usually a hiccup: ask once more before counting it
    if (!closedPort && !data.retried) {
        logDebug "${data.action} got no answer (${why}); trying once more"
        pauseExecution(STEP_GAP_MS)
        soap(data.service as String, data.action as String, (data.args ?: "") as String,
             (data.step ? [step: data.step] : [:]) + (data.change ? [change: data.change] : [:]) + [retried: true])
        return
    }
    int n = ((state.failures ?: 0) as int) + 1
    state.failures = n
    if (!state.outageSince) state.outageSince = now()
    if (data.action == "SetAttributes") {
        // Keep what was asked for (the latest of each) and apply it when the heater answers again
        Map missed = (state.missed ?: [:]) as Map
        ([data.step] + ((state.queue ?: []) as List).drop(1)).each { if (it) missed.putAll(it as Map) }
        state.missed = missed
        state.queue = []
        log.warn "${device.displayName}: the heater didn't answer (${why}). It will get ${missed} when it's back."
    } else if (data.change) {
        // Not kept for later: a schedule that starts heating on its own shouldn't appear by surprise
        log.warn "${device.displayName}: the heater didn't answer (${why}), so stored schedule '${data.change.label}' may not have been ${data.change.what}. " +
                 "Check storedSchedules once it's back, and try again."
        state.remove("rulesAt")
    } else {
        logDebug "${data.action} failed: ${why}"
    }
    // A closed port means it may have moved (it picks one of 49152–49155 when it starts); try the next one.
    // No answer at all means it's off or off the network, and a different port won't help.
    int current = (state.port ?: PORTS[0]) as int
    if (closedPort && !settings.port && (data.port as Integer) == current) {
        int i = PORTS.indexOf(current)
        state.port = PORTS[(i + 1) % PORTS.size()]
        logDebug "trying port ${state.port} next"
    }
    if (n >= OFFLINE_AFTER && setHealth("offline") != "offline") {
        if (currentHeaterMode() == "off") {
            log.warn "${device.displayName}: the heater isn't answering. It was last seen off, and a heater that's off turns off its Wi-Fi: " +
                     "someone needs to press its power button."
        } else {
            log.warn "${device.displayName}: the heater isn't answering at ${ip()} (${why})"
        }
    }
}

private void succeeded() {
    state.failures = 0
    if (state.outageSince) {
        // It was unreachable for a while; the next mode reading says whether it restarted into Frost Protect
        state.remove("outageSince")
        state.cameBack = true
        if (state.missed) runIn(1, "poll")
    }
    if (setHealth("online") == "offline") {
        logInfo "back online"
        // A heater that restarted has forgotten our subscription
        if (useEventsOn()) { state.remove("sid"); runIn(2, "subscribe") }
    }
}

// Sets healthStatus and returns what it was. Replies that arrive together each see the
// change only once, so it's logged once.
private String setHealth(String v) {
    def prev = HEALTH.put("${device.id}".toString(), v)
    if (prev == null) prev = device.currentValue("healthStatus")
    sendIfChanged("healthStatus", v)
    prev?.toString()
}

// Events from the heater reach the device whose network ID is the heater's IP address in hex.
// (Not its MAC: the one the heater reports is one off from the one it uses on Wi-Fi.)
private void setNetworkId() {
    List parts = ip().tokenize(".")
    if (parts.size() != 4 || !parts.every { it.isInteger() && (it as int) in 0..255 }) {
        log.warn "${device.displayName}: ${ip()} isn't an IP address like 192.168.1.50; live updates need one"
        return
    }
    String hex = parts.collect { String.format("%02X", it as int) }.join("")
    if (device.deviceNetworkId == hex) return
    try {
        device.setDeviceNetworkId(hex)
        logDebug "network ID set to ${hex} (the heater's IP address in hex)"
    } catch (Exception e) {
        log.warn "${device.displayName}: couldn't set the network ID to ${hex} (${e.message}). " +
                 "Is another device already using it? Live updates won't arrive until that's sorted; polling still works."
    }
}

private static String safeError(resp) {
    try { return resp.errorMessage } catch (Exception e) { return null }
}

// ── Live updates (UPnP events) ────────────────────────────────────────────

private boolean useEventsOn() { settings.useEvents != false }

// Subscribes, or renews when we hold a subscription. Renewed well before it runs out.
def subscribe() {
    if (!useEventsOn() || !ip()) return
    String host = "${ip()}:${state.port ?: PORTS[0]}"
    Map headers = [HOST: host, TIMEOUT: "Second-${SUB_SECS}"]
    if (state.sid) headers.SID = state.sid
    else {
        headers.CALLBACK = "<http://${location.hub.localIP}:39501/>"
        headers.NT = "upnp:event"
    }
    logDebug "${state.sid ? 'renewing' : 'requesting'} live updates"
    sendHubCommand(new hubitat.device.HubAction([method: "SUBSCRIBE", path: EVENT_PATH, headers: headers],
                                                device.deviceNetworkId, [callback: "subscribeResponse"]))
    runIn(SUB_SECS - 300, "subscribe")
}

def subscribeResponse(resp) {
    Map h = [:]
    Integer status = null
    try {
        Map msg = parseLanMessage(resp.description)
        h = (msg?.headers ?: [:]).collectEntries { k, v -> [k?.toString()?.toUpperCase(), v] }
        status = httpStatus(msg)
    } catch (Exception e) {
        logDebug "subscription answer unreadable: ${e.message}"
    }
    String sid = h.SID
    if (sid) {
        if (sid != state.sid) logDebug "live updates on (${sid})"
        state.sid = sid
    } else if (state.sid && status && status >= 400) {
        // The heater no longer knows our subscription (it restarted): ask for a new one
        logDebug "renewal refused (HTTP ${status}); subscribing again"
        state.remove("sid")
        state.cameBack = true
        runIn(1, "poll")
        runIn(2, "subscribe")
    }
}

// The hub gives the status line of these answers as the first header, with no value
// ("HTTP/1.1 412 PRECONDITION FAILED"), and leaves `status` out.
private static Integer httpStatus(Map msg) {
    if (msg?.status) return msg.status as Integer
    String line = msg?.headers?.keySet()?.find { it?.toString()?.toUpperCase()?.startsWith("HTTP/") }
    if (!line) return null
    def m = line =~ /(?i)^HTTP\/\S+\s+(\d{3})/
    return m.find() ? m.group(1) as Integer : null
}

private void unsubscribe() {
    if (!state.sid || !ip()) { state.remove("sid"); return }
    sendHubCommand(new hubitat.device.HubAction([method: "UNSUBSCRIBE", path: EVENT_PATH,
                                                 headers: [HOST: "${ip()}:${state.port ?: PORTS[0]}", SID: state.sid]],
                                                device.deviceNetworkId))
    state.remove("sid")
}

// Events from the heater arrive here. They're routed to this device because its network ID
// is the heater's IP address in hex, which the driver sets when it starts.
def parse(String description) {
    Map msg = parseLanMessage(description)
    String body = msg?.body
    if (!body) return
    logDebug "event body: ${body.length() > 600 ? body.take(600) + '…' : body}"
    Map attrs = attributesFrom(body)
    if (attrs) {
        logDebug "event ${attrs}"
        state.eventsSeen = true
        succeeded()
        applyAttributes(attrs, "event")
    } else {
        // Some other notification (e.g. basicevent); read the full state instead
        logDebug "event without attributes; checking the heater"
        runIn(1, "poll")
    }
}

// ── Heater state into attributes ──────────────────────────────────────────

// Returns true when the heater turned out to have come back in Frost Protect on its own
boolean applyAttributes(Map a, String source = "poll") {
    if (!a) return false
    if (a.TempUnit != null) state.unit = a.TempUnit == "0" ? "C" : "F"
    String prevMode = currentHeaterMode()
    String mode = a.Mode?.isInteger() ? MODE_NAMES[a.Mode as int] : null
    boolean frostAfterRestart = false
    if (mode) {
        frostAfterRestart = checkRestart(prevMode, mode, source)
        sendIfChanged("heaterMode", mode, "heater mode is ${mode}")
        // With Off set to Frost Protect, Frost Protect is what "off" looks like
        boolean isOff = mode in offModes()
        sendIfChanged("thermostatMode", isOff ? "off" : "heat")
        sendIfChanged("switch", isOff ? "off" : "on", "switched ${isOff ? 'off' : 'on'}")
        if (mode in HEAT_MODES) state.lastHeatMode = mode
        if (mode in HEAT_MODES && prevMode == "frostProtect") resetOverheat("heating was turned back on")
    }
    BigDecimal temp = number(a.Temperature)
    if (temp != null) reportTemperature(temp)
    BigDecimal set = number(a.SetTemperature)
    if (set != null) {
        def shown = inHubScale(set, 0)
        sendIfChanged("heatingSetpoint", shown, "heating setpoint is ${fmtDevice(set)}", scaleUnit())
        sendIfChanged("thermostatSetpoint", shown, null, scaleUnit())
        int setF = deviceToF(set).setScale(0, BigDecimal.ROUND_HALF_UP) as int
        state.lastSetF = setF
        // Remember the setpoint the heater was really heating to, not Frost Protect's 40
        String m = mode ?: prevMode
        if (m in HEAT_MODES && !(prevMode == "frostProtect" && setF == FROST_F)) state.comfortF = setF
    }
    if (a.RunMode != null) {
        boolean run = a.RunMode.toString() == "1"
        sendIfChanged("runMode", run ? "on" : "off", run ? "continuous Run is on" : "continuous Run is off")
    } else if (source == "event" && set != null && deviceToF(set) >= MAX_F) {
        // A setpoint pushed at the top of the range may mean the panel went into Run; events don't always say
        runIn(2, "poll")
    }
    if (a.TimeRemaining?.isInteger()) {
        int theirs = a.TimeRemaining as int
        if (theirs > 0 && !((state.heaterTimer ?: 0) as int)) {
            log.warn "${device.displayName}: a timer was set on the heater itself (${theirs} min). When it runs out the heater turns fully off " +
                     "and drops off Wi-Fi until someone restarts it at the heater. The heater ignores remote requests to cancel it, so cancel it " +
                     "with the heater's own buttons, and use this driver's timer instead."
        }
        state.heaterTimer = theirs
        sendIfChanged("heaterTimer", theirs, theirs ? "heater's own timer: ${theirs} min left" : "heater's own timer is off", "min")
        showTimeRemaining()
    }
    updateOperatingState(mode ?: prevMode, temp, set)
    String nowMode = mode ?: prevMode
    Integer readSetF = set != null ? (deviceToF(set).setScale(0, BigDecimal.ROUND_HALF_UP) as int) : null
    enforceSetpointCap(nowMode, readSetF, a.RunMode?.toString() == "1")
    if (temp != null) evaluateOverheat(deviceToF(temp), nowMode, readSetF)
    return frostAfterRestart
}

// The heater reads the room in whole degrees, so while it holds a setpoint the reading
// flips back and forth every minute or two, often by 2 °F (it seems to measure in °C).
// The temperature attribute gets a change of 1–2 °F only once it has held for
// TEMP_SETTLE_S; a bigger change goes through at once. Operating state and overheat protection use every raw reading.
private void reportTemperature(BigDecimal temp) {
    state.rawTemp = temp
    def shown = state.shownTemp != null ? state.shownTemp as BigDecimal : null
    if (shown == null || (deviceToF(temp) - deviceToF(shown)).abs() >= TEMP_JUMP_F) { showTemperature(temp); return }
    if (temp == shown) {
        // Back where it was: the change didn't stick
        if (state.tempPending != null) { state.remove("tempPending"); state.remove("tempPendingAt"); unschedule("settleTemperature") }
        return
    }
    if (state.tempPending == null || (state.tempPending as BigDecimal) != temp) {
        state.tempPending = temp
        state.tempPendingAt = now()
        runIn(TEMP_SETTLE_S, "settleTemperature")
    } else if (now() - ((state.tempPendingAt ?: now()) as long) >= TEMP_SETTLE_S * 1000L) {
        showTemperature(temp)   // held long enough (the timer may have been lost to a save or restart)
    }
}

def settleTemperature() {
    if (state.tempPending != null) showTemperature(state.tempPending as BigDecimal)
}

private void showTemperature(BigDecimal temp) {
    state.shownTemp = temp
    state.remove("tempPending")
    state.remove("tempPendingAt")
    unschedule("settleTemperature")
    sendIfChanged("temperature", inHubScale(temp, 1), "temperature is ${fmtDevice(temp)}", scaleUnit())
}

// The heater usually comes back from a power cut or restart in the mode it was in, but
// sometimes in Frost Protect. A room someone is counting on being warm then isn't. Say
// so (resumedInFrostProtect, and the log) and leave it there: turning heat back on after
// a restart nobody explained is for the user to decide, with a rule if they want it.
//
// Signs it restarted: it was unreachable for a while, its event subscription was gone, or
// (once events are known to work) a mode change turned up in a poll with no event for it.
private boolean checkRestart(String prevMode, String mode, String source) {
    boolean cameBack = state.cameBack == true
    if (cameBack) state.remove("cameBack")
    if (!cameBack && source == "poll" && mode != prevMode && useEventsOn() && state.sid && state.eventsSeen &&
        now() - ((state.modeSetAt ?: 0L) as long) > OWN_CHANGE_MS) cameBack = true
    boolean asked = ((state.missed ?: [:]) as Map).Mode?.toString() == "1" || now() - ((state.modeSetAt ?: 0L) as long) <= OWN_CHANGE_MS
    if (cameBack && mode == "frostProtect" && prevMode in HEAT_MODES && !asked) {
        log.warn "${device.displayName}: the heater came back in Frost Protect after being in ${prevMode}. It sometimes does that after " +
                 "a power cut or restart. It's left in Frost Protect; turn it back on if the room should be warm."
        sendEvent(name: "resumedInFrostProtect", value: "true", isStateChange: true,
                  descriptionText: "${device.displayName} came back in Frost Protect (it had been in ${prevMode})")
        return true
    }
    if (mode != "frostProtect") sendIfChanged("resumedInFrostProtect", "false")
    return false
}

// ── Overheat protection ───────────────────────────────────────────────────
//
// The room must stay at or under the limit in Preferences. In steps, each only if the
// one before didn't work:
//   0  the setpoint is kept HEADROOM_F below the limit, whoever sets it (Run, which the
//      heater reports as RunMode 1, counts as above any limit; writing a setpoint ends it)
//   1  room over the limit while heating: lower the setpoint LOWER_BY_F more; keep heating
//   2  still over the limit STAGE1_WAIT_MS later, or the TRIPS_FOR_STAGE2th time over the
//      limit in TRIP_WINDOW_MS: Frost Protect, until someone turns heat back on
//   3  in Frost Protect from step 2 and the room is still climbing (EMERGENCY_OVER_F over the
//      limit, or still over it STAGE2_WAIT_MS later): alert; really off only if Emergency
//      off is on and confirmed
// All of it runs on the heater's own temperature reading, so it can't catch a broken
// sensor, and only while the hub can reach the heater.

private int limitF() {
    def v = settings.maxRoomTemp
    if (v == null || v.toString().trim() == "") return DEFAULT_LIMIT_F
    toF(v as BigDecimal).setScale(0, BigDecimal.ROUND_HALF_UP) as int
}

private int maxSetF() { Math.max(HEAT_MIN_F, Math.min(MAX_F, limitF() - HEADROOM_F)) }

private boolean emergencyOffOn() { settings.emergencyOff == true && settings.emergencyOffConfirmed == true }

private void enforceSetpointCap(String mode, Integer setF, boolean running) {
    if (!(mode in HEAT_MODES)) return
    int top = maxSetF()
    if (state.comfortF != null && (state.comfortF as int) > top) state.comfortF = top
    if ((setF == null || setF <= top) && !running) return
    if (now() - ((state.capSentAt ?: 0L) as long) < 60000L) return   // already on its way
    state.capSentAt = now()
    log.warn "${device.displayName}: " + (running ? "the heater is in continuous Run, which is more than" : "setpoint ${fmt(setF)} is above what") +
             " your room limit allows; set to ${fmt(top)}. To allow higher, raise Highest room temperature allowed in Preferences."
    queueSet([[SetTemperature: top]])
}

private void evaluateOverheat(BigDecimal tempF, String mode, Integer setF) {
    int lim = limitF()
    int stage = (state.ohStage ?: 0) as int
    long t = now()
    boolean over = tempF > lim
    if (!over) {
        state.remove("ohOverSince")
        if (stage == 1) setOverheatStage(0, "room is back at or under ${fmt(lim)}; the lowered setpoint stays")
        return
    }
    boolean newTrip = !state.ohOverSince
    if (newTrip) {
        state.ohOverSince = t
        List trips = ((state.ohTrips ?: []) as List).findAll { t - (it as long) < TRIP_WINDOW_MS } + [t]
        state.ohTrips = trips
    }
    if (stage == 0 && mode in HEAT_MODES) {
        if (((state.ohTrips ?: []) as List).size() >= TRIPS_FOR_STAGE2) toFrost("the room has gone over ${fmt(lim)} ${TRIPS_FOR_STAGE2} times in 24 hours")
        else lowerSetpoint(lim, setF)
    } else if (stage == 1 && !(mode in HEAT_MODES)) {
        setOverheatStage(0, "the heater isn't heating any more")
    } else if (stage == 1 && t - ((state.ohStageAt ?: t) as long) >= STAGE1_WAIT_MS) {
        toFrost("the room is still over ${fmt(lim)} 30 minutes after the setpoint was lowered")
    } else if (stage == 2 && mode == "frostProtect") {
        // The first reading in Frost Protect is the baseline for "still climbing"
        if (state.ohStageTempF == null) { state.ohStageTempF = tempF; return }
        BigDecimal startF = (state.ohStageTempF ?: tempF) as BigDecimal
        boolean climbing = tempF > startF
        if (climbing && (tempF >= lim + EMERGENCY_OVER_F || t - ((state.ohStageAt ?: t) as long) >= STAGE2_WAIT_MS)) emergency(tempF, lim)
    }
}

private void lowerSetpoint(int lim, Integer setF) {
    int target = Math.max(HEAT_MIN_F, Math.min(setF ?: maxSetF(), maxSetF()) - LOWER_BY_F)
    if (setF != null && target >= setF) {
        // Already at the heater's lowest heating setpoint: lowering can't help
        toFrost("the room went over ${fmt(lim)} with the setpoint already at the heater's lowest (${fmt(HEAT_MIN_F)})")
        return
    }
    state.comfortF = target
    setOverheatStage(1, "the room went over ${fmt(lim)}; setpoint lowered to ${fmt(target)}")
    queueSet([[SetTemperature: target]])
}

private void toFrost(String why) {
    setOverheatStage(2, "${why}; switching to Frost Protect until someone turns heat back on")
    state.modeSetAt = now()
    queueSet([[Mode: modeCode("frostProtect")]])
}

private void emergency(BigDecimal tempF, int lim) {
    String what = "the room is at ${fmt(tempF.setScale(0, BigDecimal.ROUND_HALF_UP) as int)} and still climbing in Frost Protect (limit ${fmt(lim)})"
    if (emergencyOffOn()) {
        setOverheatStage(3, "EMERGENCY: ${what}; turning the heater fully off. It will drop off Wi-Fi until someone presses its power button.")
        queueSet([[Mode: 0]])
    } else {
        setOverheatStage(3, "EMERGENCY: ${what}. Check the heater now. (Emergency off isn't on, so the driver can't turn it fully off.)")
    }
}

private void setOverheatStage(int stage, String why) {
    int before = (state.ohStage ?: 0) as int
    state.ohStage = stage
    state.ohStageAt = now()
    if (stage == 2) state.ohStageTempF = null
    if (stage > before) log.warn "${device.displayName}: overheat protection: ${why}"
    else logInfo "overheat protection: ${why}"
    sendEvent(name: "overheatProtection", value: OVERHEAT_STAGES[stage], isStateChange: stage > before,
              descriptionText: "${device.displayName} overheat protection: ${why}")
}

// Someone turned heat back on (a command, or the heater's own buttons): stages 2 and 3 end.
// The trips stay counted, so a heater that keeps overheating goes back to Frost Protect quickly.
private void resetOverheat(String why) {
    if (((state.ohStage ?: 0) as int) >= 2) setOverheatStage(0, why)
}

// Commands the heater missed while it was unreachable, applied once it answers again and
// its current state is known. The latest of each wins, so a later Off beats an earlier On.
// One exception: if it came back in Frost Protect on its own, a missed heating command
// isn't applied, for the same reason the driver doesn't undo that fallback.
private void catchUp(boolean frostAfterRestart) {
    Map miss = (state.missed ?: [:]) as Map
    if (!miss) return
    state.remove("missed")
    Integer wantCode = miss.Mode != null ? (miss.Mode as Integer) : null
    String want = wantCode != null ? MODE_NAMES[wantCode] : null
    Integer setF = miss.SetTemperature != null ? (miss.SetTemperature as Integer) : null
    if (want in HEAT_MODES && frostAfterRestart) {
        log.warn "${device.displayName}: while it was unreachable it missed a command to switch to ${want}. That wasn't applied, " +
                 "because it came back in Frost Protect after a restart."
        if (setF != null) state.comfortF = setF
        return
    }
    String endMode = want ?: currentHeaterMode()
    List steps = []
    if (want && want != currentHeaterMode()) steps << [Mode: wantCode]
    if (setF != null) {
        if (endMode == "frostProtect") state.comfortF = setF
        else if (Math.min(setF, maxSetF()) != state.lastSetF) steps << [SetTemperature: Math.min(setF, maxSetF())]
    }
    if (!steps) return
    logInfo "applying what it missed while unreachable: ${steps}"
    queueSet(steps)
}

// Heating while a heating mode is on and the room is below the setpoint. The heater
// doesn't report whether its element is running, so this follows its thermostat's logic.
// Readings from this update are used directly; the rest come from the device.
private void updateOperatingState(String mode, BigDecimal temp, BigDecimal set) {
    BigDecimal raw = temp != null ? temp : (state.rawTemp != null ? state.rawTemp as BigDecimal : null)
    def t = raw != null ? inHubScale(raw, 1) : device.currentValue("temperature")
    def s = set != null ? inHubScale(set, 0) : device.currentValue("heatingSetpoint")
    boolean heating = mode && mode != "off" && t != null && s != null && (t as BigDecimal) < (s as BigDecimal)
    sendIfChanged("thermostatOperatingState", heating ? "heating" : "idle")
}

private void applyInformation(String text) {
    ["firmwareVersion": "firmware", "macAddress": "reportedMac", "productName": "model", "brandName": "brand", "FriendlyName": "wemoName"].each { tagName, key ->
        String v = tag(text, tagName)
        if (v && device.getDataValue(key) != v) device.updateDataValue(key, v)
    }
}

// ── Helpers ───────────────────────────────────────────────────────────────

// Name/value pairs from a GetAttributes answer or an event, however many times escaped
static Map attributesFrom(String text) {
    Map out = [:]
    if (!text) return out
    String t = unescape(text)
    (t =~ /<name>\s*(\w+)\s*<\/name>\s*<value>\s*([^<]*?)\s*<\/value>/).each { all, n, v -> out[n] = v }
    out
}

static String unescape(String s) {
    String t = s
    for (int i = 0; i < 3 && (t.contains("&lt;") || t.contains("&amp;")); i++) {
        t = t.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
    }
    t
}

static String xmlEscape(String s) {
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

static String tag(String text, String name) {
    def m = text =~ /<${name}>\s*([^<]*?)\s*<\/${name}>/
    m.find() ? m.group(1) : null
}

private static BigDecimal number(def v) {
    v?.toString()?.isBigDecimal() ? (v.toString() as BigDecimal) : null
}

private String currentHeaterMode() { device.currentValue("heaterMode")?.toString() }

private boolean reallyOff() { settings.offAction == "off" && settings.offConfirmed == true }

// The modes that count as off for switch and thermostatMode
private List offModes() { reallyOff() ? ["off"] : ["off", "frostProtect"] }

private Integer modeCode(String name) { MODE_NAMES.find { k, v -> v == name }?.key }

private String onModeName() {
    String pref = settings.onMode ?: "last"
    if (pref in HEAT_MODES) return pref
    state.lastHeatMode in HEAT_MODES ? state.lastHeatMode : "high"
}

private String hubScale() { location.temperatureScale == "C" ? "C" : "F" }
private String scaleUnit() { "°${hubScale()}" }
private String deviceUnit() { state.unit ?: "F" }

private BigDecimal deviceToF(BigDecimal v) { deviceUnit() == "C" ? v * 9 / 5 + 32 : v }

// A °F setpoint in the heater's own unit, whole degrees
private def toDevice(def f) { deviceUnit() == "C" ? (((f as BigDecimal) - 32) * 5 / 9).setScale(0, BigDecimal.ROUND_HALF_UP) : f }

// A hub-scale value (what a user or app sends) in °F
private BigDecimal toF(BigDecimal v) { hubScale() == "C" ? v * 9 / 5 + 32 : v }

// A device reading in the hub's scale
private def inHubScale(BigDecimal v, int places) {
    BigDecimal f = deviceToF(v)
    BigDecimal out = hubScale() == "C" ? (f - 32) * 5 / 9 : f
    out = out.setScale(places, BigDecimal.ROUND_HALF_UP)
    places == 0 ? (out as int) : out
}

private String fmtDevice(BigDecimal v) { "${inHubScale(v, 1)}${scaleUnit()}" }
private String fmt(int f) {
    hubScale() == "C" ? "${(((f - 32) * 5 / 9) as BigDecimal).setScale(1, BigDecimal.ROUND_HALF_UP)}°C" : "${f}°F"
}

private void sendIfChanged(String name, def value, String text = null, String unit = null) {
    if (device.currentValue(name)?.toString() == value?.toString()) return
    Map e = [name: name, value: value]
    if (unit) e.unit = unit
    if (text) {
        e.descriptionText = "${device.displayName} ${text}"
        if (txtEnable) log.info e.descriptionText
    }
    sendEvent(e)
}

private void logInfo(String m) { if (txtEnable) log.info "${device.displayName}: ${m}" }
private void logDebug(String m) { if (logEnable) log.debug "${device.displayName}: ${m}" }
