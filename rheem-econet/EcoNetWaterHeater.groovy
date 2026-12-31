/**
 * Rheem EcoNet Water Heater — Hubitat Driver
 * Version: 1.0.0
 *
 * Inspired by the Home Assistant pyeconet integration.
 * Uses the ClearBlade cloud REST API for polling and MQTT for commands.
 *
 * Commands: MQTT topic user/{accountId}/device/desired on port 1884, with the
 * REST bridge POST /api/v/1/message/{systemKey}/publish as fallback.
 *
 * Handles all three EcoNet water heater control styles:
 *   - @MODE only          (enumerated modes, no separate on/off)
 *   - @ENABLED + @MODE    (on/off plus mode selection)
 *   - @ENABLED only       (simple on/off, no modes)
 *
 * Code shared with the thermostat driver (login, polling, unit selection,
 * commands) is copied in at the bottom of this file from shared/EcoNetCommon.groovy.
 * Edit it there and run tools/build.py — see DEVELOPING.md.
 */

import groovy.json.JsonOutput
import groovy.transform.Field

metadata {
    definition(
        name: "Rheem EcoNet Water Heater",
        namespace: "brossow",
        author: "brossow",
        importUrl: "https://raw.githubusercontent.com/brossow/hubitat-drivers/main/rheem-econet/EcoNetWaterHeater.groovy",
        singleThreaded: true   // a poll and a command must not overwrite each other's state
    ) {
        capability "Actuator"
        capability "Sensor"
        capability "Switch"                   // on() / off()
        capability "ThermostatHeatingSetpoint" // heatingSetpoint + setHeatingSetpoint()
        capability "ThermostatOperatingState"  // thermostatOperatingState (heating / idle)
        capability "ThermostatMode"            // thermostatMode, supportedThermostatModes, heat() auto() … — for Rule Machine
        capability "EnergyMeter"               // energy — kWh used today, from the Rheem app's Usage Report
        capability "Refresh"
        capability "Initialize"

        attribute "waterHeaterMode",           "string"   // current mode display name
        attribute "supportedWaterHeaterModes", "string"   // JSON array of the modes this heater offers
        attribute "thermostatSetpoint",        "number"   // alias for heatingSetpoint (used by some apps)
        attribute "hotWaterLevel",             "number"   // 0 / 33 / 66 / 100
        attribute "online",                    "enum", ["true", "false"]
        attribute "awayMode",                  "enum", ["away", "home"]
        // Product Health, as the Rheem app shows it. Only units with the hardware report these.
        attribute "leakSensor",                "enum", ["connected", "not connected"]
        attribute "shutoffValve",              "enum", ["open", "closed"]
        attribute "tankHealth",                "number"   // % — "Element Health" in the app on heat pump units
        attribute "compressorHealth",          "number"   // % — heat pump units only
        attribute "tankHealthStatus",          "string"   // the app's text, e.g. "Element operating normally"
        attribute "compressorHealthStatus",    "string"   // e.g. "Compressor life is normal"
        attribute "demandResponse",            "enum", ["active", "inactive"]   // utility load-control event
        attribute "alertCount",                "number"   // active alerts in the Rheem app
        attribute "scheduleStatus",            "string"   // e.g. "Following Schedule", or "none"
        attribute "wifiSignal",     "number"   // dBm; arrives only with live updates
        attribute "liveUpdateStatus", "enum", ["connected", "reconnecting", "off"]
        // Usage Report. energy (EnergyMeter) is today's kWh too; these say what they are.
        attribute "energyToday",               "number"   // kWh, or kBTU on gas heaters, as the app shows it
        attribute "energyLast24Hours",         "number"   // kWh, or kBTU on gas heaters
        attribute "waterUsageToday",           "number"   // gallons
        attribute "waterUsageLast24Hours",     "number"   // gallons

        command "setWaterHeaterMode", [[
            name: "Mode", type: "ENUM",
            constraints: ["off", "electric", "energy saving", "heat pump",
                          "high demand", "gas", "performance", "vacation"]
        ]]
        command "resumeSchedule"   // the app's Resume button: end an override and follow the schedule
        command "setAwayMode", [[
            name: "Away Mode", type: "ENUM", constraints: ["away", "home"]
        ]]
    }

    preferences {
        input name: "email",        type: "text",     title: "EcoNet Email",     required: true
        input name: "password",     type: "password", title: "EcoNet Password",  required: true
        // Not "required" on purpose: on a new install there is no way to know a serial
        // until the driver has connected once, so requiring it would block the first save.
        // The driver fills it in itself — see adoptSelection().
        input name: "deviceSerial", type: "text",
              title: "Water heater serial number — leave blank to fill in automatically (see README for multiple water heaters)",
              required: false
        input name: "tempUnit",     type: "enum",     title: "Temperature unit",
              options: ["F", "C"], defaultValue: "F", required: true
        input name: "pollInterval", type: "enum",     title: "Poll interval",
              options: ["1 minute", "5 minutes", "10 minutes", "15 minutes", "30 minutes", "1 hour"],
              defaultValue: "5 minutes", required: true
        input name: "liveUpdates", type: "bool", defaultValue: false,
              title: "Live updates (experimental) — show changes as they happen, over the same connection the Rheem app uses"
        input name: "logEnable",    type: "bool",     title: "Enable debug logging", defaultValue: false
    }
}

// ---------------------------------------------------------------------------
// Constants
// ---------------------------------------------------------------------------
@Field String DRIVER_VERSION = "1.0.0"
@Field String LOG_TAG        = "EcoNet WH"
@Field String UNIT_NOUN      = "water heater"
@Field String UNIT_TITLE     = "Water heater"
@Field String ROSTER_KEY     = "waterHeater"

// Cleaned @MODE enumText string (uppercase, no spaces/underscores/slashes) → display name
// null means "resolve dynamically based on device type" (ELECTRICGAS case)
@Field Map ECONET_MODE_TO_DISPLAY = [
    "OFF"           : "off",
    "ELECTRICMODE"  : "electric",
    "ELECTRIC"      : "electric",
    "ENERGYSAVING"  : "energy saving",
    "ENERGYSAVER"   : "energy saving",   // firmware alias
    "HEATPUMPONLY"  : "heat pump",
    "HEATPUMP"      : "heat pump",       // firmware alias
    "HIGHDEMAND"    : "high demand",
    "GAS"           : "gas",
    "PERFORMANCE"   : "performance",
    "VACATION"      : "vacation",
    "ELECTRICGAS"   : null,              // resolved per-device below
]

// Display name → cleaned enumText key (for command lookup)
@Field Map DISPLAY_TO_ECONET = [
    "off"          : "OFF",
    "electric"     : "ELECTRICMODE",
    "energy saving": "ENERGYSAVING",
    "heat pump"    : "HEATPUMPONLY",
    "high demand"  : "HIGHDEMAND",
    "gas"          : "GAS",
    "performance"  : "PERFORMANCE",
    "vacation"     : "VACATION",
]

// Modes in which the heater is not keeping water hot. Off for the Switch capability as
// well as for thermostatMode, so the two never disagree; on() restores the last other mode.
@Field List INACTIVE_MODES = ["off", "vacation"]

// Water heater display name → Hubitat thermostat mode (for Rule Machine compatibility)
@Field Map WH_MODE_TO_THERMOSTAT = [
    "off"          : "off",
    "vacation"     : "off",           // treated as off from RM's perspective
    "energy saving": "auto",
    "heat pump"    : "heat",
    "electric"     : "heat",
    "gas"          : "heat",
    "performance"  : "heat",
    "high demand"  : "emergency heat",
]

// ---------------------------------------------------------------------------
// Lifecycle  (installed, updated and refresh are in the shared code)
// ---------------------------------------------------------------------------
def initialize(ignored = null) {
    logDebug "Initializing"
    // Start clean, but keep the mode on() restores: initialize also runs at every hub
    // startup, and wiping it there meant on() forgot a mode the user had set.
    def lastActiveMode = state.lastActiveMode
    state.clear()
    if (lastActiveMode) state.lastActiveMode = lastActiveMode
    // Renamed to supportedWaterHeaterModes in 0.4.0; don't leave the old value showing.
    // Cosmetic only, so it must never stop the driver starting.
    try {
        device.deleteCurrentState("supportedModes")
    } catch (Exception e) {
        logDebug "Could not clear the old supportedModes attribute: ${e.message}"
    }
    startSession()
}

// ---------------------------------------------------------------------------
// Hooks for the shared code
// ---------------------------------------------------------------------------
List unitsIn(Map equip) {
    return (equip?.device_type == "WH") ? [equip] : []
}

void applyUnit(Map equip) {
    logDebug "Water heater type ${equip["@TYPE"]}"
    // Device capabilities, for sending commands
    state.genericType   = equip["@TYPE"]   // e.g. gasWaterHeater, tanklessWaterHeater, heatPumpWaterHeater
    state.supportsMode  = (equip["@MODE"] != null)
    state.supportsOnOff = (equip["@ENABLED"] != null)
    state.modeEnumText  = enumTextOf(equip["@MODE"])
    state.setpointLow   = intField(constraintsOf(equip["@SETPOINT"])?.lowerLimit)
    state.setpointHigh  = intField(constraintsOf(equip["@SETPOINT"])?.upperLimit)

    updateAttributes(equip)

    // Energy and water use are separate requests, made hourly. Start them with the
    // first poll that finds the unit, since they need the unit's ids.
    if (!state.usageScheduled) {
        state.usageScheduled = true
        scheduleUsage()
    }
}

// ---------------------------------------------------------------------------
// Attributes
// ---------------------------------------------------------------------------
void updateAttributes(Map equip) {
    def unit = tempUnitLabel()

    // Setpoint (water temperature target)
    def sp = intField(equip["@SETPOINT"])
    if (sp != null) {
        def disp = toDisplayTemp(sp as Integer)
        sendEvent(name: "heatingSetpoint",    value: disp, unit: unit)
        sendEvent(name: "thermostatSetpoint", value: disp, unit: unit)
    }

    // Current mode — resolves @ENABLED + @MODE + device type into a single display name
    def modeDisplay = resolveModeDisplay(equip)
    if (modeDisplay != null) {
        sendEvent(name: "waterHeaterMode", value: modeDisplay)
        sendEvent(name: "switch",          value: (modeDisplay in INACTIVE_MODES) ? "off" : "on")
        def tMode = WH_MODE_TO_THERMOSTAT[modeDisplay]
        if (tMode) sendEvent(name: "thermostatMode", value: tMode)
        if (!(modeDisplay in INACTIVE_MODES)) state.lastActiveMode = modeDisplay
    }

    // Supported modes (read dynamically from device — never hardcoded)
    def supportedModes = buildSupportedModes(equip)
    if (supportedModes) {
        sendEvent(name: "supportedWaterHeaterModes", value: JsonOutput.toJson(supportedModes))
        state.supportedModesList = supportedModes
        // Derive the RM thermostat mode subset from the water heater's supported modes
        def tModes = []
        if (supportedModes.any { it in ["heat pump", "electric", "gas", "performance"] }) tModes << "heat"
        if (supportedModes.contains("energy saving")) tModes << "auto"
        if (supportedModes.contains("high demand"))   tModes << "emergency heat"
        if (supportedModes.contains("off") || supportedModes.contains("vacation")) tModes << "off"
        sendEvent(name: "supportedThermostatModes", value: JsonOutput.toJson(tModes))
    }

    // Operating state — @RUNNING is a non-empty string when active
    def running = equip["@RUNNING"]
    if (running != null) {
        sendEvent(name: "thermostatOperatingState", value: (running != "") ? "heating" : "idle")
    }

    // Hot water tank level (derived from icon name in the API response)
    def hotWater = equip["@HOTWATER"]
    if (hotWater != null) {
        def level = parseHotWaterLevel(hotWater as String)
        if (level != null) sendEvent(name: "hotWaterLevel", value: level, unit: "%")
    }

    // Online / connectivity
    def connected = equip["@CONNECTED"]
    if (connected != null) sendEvent(name: "online", value: connected.toString())

    // Away mode
    def away = equip["@AWAY"]
    if (away != null) sendEvent(name: "awayMode", value: away ? "away" : "home")
    // A vacation shows up as away, so the heater being home again means it has ended
    if (away != null && !away) state.remove("vacationSent")

    updateProductHealth(equip)

    // A utility load-control (demand response) event. The field's value is empty when
    // none is running; while one is, the app tells the user the tank temperature has
    // been changed for it.
    if (equip.containsKey("@DRACTIVE")) {
        def dr = fieldValue(equip["@DRACTIVE"])?.toString()?.trim()?.toLowerCase()
        sendEvent(name: "demandResponse", value: (dr && !(dr in ["0", "false"])) ? "active" : "inactive")
    }
}

// Product Health. Each attribute is sent only when the unit reports the field, so a
// heater without a leak sensor or shut-off valve doesn't show one as missing.
void updateProductHealth(Map equip) {
    def leak = equip["@LEAKINSTALLED"]
    if (leak instanceof Map && leak.value != null) {
        sendEvent(name: "leakSensor", value: leak.value.toString() == "1" ? "connected" : "not connected")
    }

    // The app shows this field's title as is: "Shut-OFF Valve - Open" or "- Closed"
    def valve = (equip["@VALVESTATUS"] instanceof Map) ? equip["@VALVESTATUS"].title?.toString()?.toLowerCase() : null
    if (valve?.startsWith("shut-off valve - ")) {
        def position = valve.substring("shut-off valve - ".length()).trim()
        if (position in ["open", "closed"]) sendEvent(name: "shutoffValve", value: position)
    }

    def tank = percentValue(equip["@TANK"])
    if (tank != null) sendEvent(name: "tankHealth", value: tank, unit: "%")
    def tankStatus = statusText(equip["@TANK"])
    if (tankStatus) sendEvent(name: "tankHealthStatus", value: tankStatus)

    // On a heat pump unit @COMBUSTION is the compressor's health. On a gas heater the
    // same field presumably means combustion, which is unverified, so it isn't reported.
    if ((state.genericType as String)?.toLowerCase()?.contains("heatpump")) {
        def compressor = percentValue(equip["@COMBUSTION"])
        if (compressor != null) sendEvent(name: "compressorHealth", value: compressor, unit: "%")
        def compressorStatus = statusText(equip["@COMBUSTION"])
        if (compressorStatus) sendEvent(name: "compressorHealthStatus", value: compressorStatus)
    }
}

// The text the app shows under a Product Health bar
String statusText(def field) {
    def s = (field instanceof Map) ? field.status?.toString()?.trim() : null
    return s ?: null
}

Integer percentValue(def field) {
    def v = (field instanceof Map) ? field.value : null
    if (v == null || !v.toString().isNumber()) return null
    return (v.toString() as BigDecimal).setScale(0, BigDecimal.ROUND_HALF_UP).intValue()
}

// ---------------------------------------------------------------------------
// Energy and water use  ——  POST /code/{systemKey}/dynamicAction
//
// The Rheem app's Usage Report. It isn't in the regular poll: each kind takes a
// request of its own, made hourly, at five past, so a new day's total appears soon
// after midnight. A request covers one calendar day and returns an entry per hour,
// named for the hour it ENDS: "1" is midnight to 1 am, and "0" is 11 pm to midnight
// (the entries arrive 1, 2 … 23, 0). Today's total is the sum of today's hours; the
// last 24 hours are today's up to and including the current one, plus yesterday's
// later ones. Yesterday's hours are kept rather than fetched every
// hour, and refreshed until 3 am in case late readings are still arriving.
// ---------------------------------------------------------------------------
@Field Map USAGE_KINDS = [
    energy: [label: "energy use", usageType: "energyUsage", resultKey: "energy_usage",
             todayAttr: "energyToday", last24Attr: "energyLast24Hours",
             // EnergyMeter's own attribute, for apps that look for the capability. Same
             // value as energyToday, which is there so the device page says what it is.
             standardAttr: "energy"],
    water : [label: "water use",  usageType: "waterUsage",  resultKey: "water_usage",
             todayAttr: "waterUsageToday", last24Attr: "waterUsageLast24Hours"],
]
@Field Integer YESTERDAY_SETTLED_HOUR = 3
@Field BigDecimal KWH_PER_KBTU = 0.29307107

void scheduleUsage() {
    unschedule("fetchUsage")
    schedule("0 5 * * * ?", "fetchUsage")
    runIn(5, "fetchUsage")
}

void fetchUsage() {
    // Not logged in, or no unit selected: the next poll sorts that out, and the
    // following hourly run tries again.
    if (!state.userToken || !state.deviceId || !state.serialNumber) return
    USAGE_KINDS.each { kind, k ->
        if (!state[kind + "Unsupported"]) updateUsage(kind as String, k as Map)
    }
    if (USAGE_KINDS.keySet().every { state[it + "Unsupported"] }) unschedule("fetchUsage")
}

void updateUsage(String kind, Map k) {
    def tz        = location?.timeZone ?: TimeZone.getDefault()
    def nowDate   = new Date(now())
    String today  = nowDate.format("yyyy-MM-dd", tz)
    // Noon minus a day is yesterday whatever daylight saving does
    def noon      = Date.parse("yyyy-MM-dd HH:mm", "${today} 12:00", tz)
    String yesterday = new Date(noon.time - 86_400_000L).format("yyyy-MM-dd", tz)
    int hour      = nowDate.format("H", tz) as int

    def result = requestUsage(k, today, tz)
    if (result.status == "unsupported") {
        state[kind + "Unsupported"] = true
        log.info "${LOG_TAG}: this ${UNIT_NOUN} doesn't report ${k.label}, so ${k.todayAttr} and ${k.last24Attr} stay empty."
        return
    }
    if (result.status != "ok") {
        usageFailed(kind, k, result.reason as String)
        return
    }
    logDebug "${k.label.capitalize()} ${today}: ${describeHours(result.hours as Map)} (${plainMessage(result.message)})"

    String unit = usageUnit(kind, result.message as String)

    Map todayHours = result.hours as Map
    def total = usageTotal(todayHours.values())
    sendEvent(name: k.todayAttr, value: total, unit: unit)
    // EnergyMeter's attribute is always kWh, so a gas heater's kBTU is converted for it
    if (k.standardAttr) {
        def kwh = (unit == "kBTU") ? (total * KWH_PER_KBTU).setScale(2, BigDecimal.ROUND_HALF_UP) : total
        sendEvent(name: k.standardAttr, value: kwh, unit: "kWh")
    }
    state.remove(kind + "ErrorLogged")

    Map past = yesterdayHours(kind, k, yesterday, tz)
    if (past == null) return   // no last-24-hours figure is better than a wrong one
    // At 18:24 the current hour is entry 19, so: today's 1–19 and yesterday's 20–24
    def window = todayHours.findAll { h, v -> hourEnding(h) <= hour + 1 }.values() +
                 past.findAll { h, v -> hourEnding(h) > hour + 1 }.values()
    sendEvent(name: k.last24Attr, value: usageTotal(window), unit: unit)
}

// Yesterday's hourly readings, from the copy kept in state when it's current
Map yesterdayHours(String kind, Map k, String yesterday, def tz) {
    String key = kind + "Yesterday"
    def kept = state[key] as Map
    def settled = Date.parse("yyyy-MM-dd HH:mm", "${new Date(now()).format('yyyy-MM-dd', tz)} ${String.format('%02d', YESTERDAY_SETTLED_HOUR)}:00", tz).time
    if (kept?.day == yesterday && (kept.fetchedAt as Long) >= settled) return kept.hours as Map

    def result = requestUsage(k, yesterday, tz)
    if (result.status != "ok") {
        logDebug "${k.label.capitalize()} for ${yesterday} unavailable (${result.reason ?: result.status})"
        return (kept?.day == yesterday) ? kept.hours as Map : null
    }
    logDebug "${k.label.capitalize()} ${yesterday}: ${describeHours(result.hours as Map)}"
    state[key] = [day: yesterday, fetchedAt: now(), hours: result.hours]
    return result.hours as Map
}

// One day's hourly readings: [status: "ok", hours: ["0": 0.1, …], message: …],
// or status "unsupported" / "failed" with a reason.
Map requestUsage(Map k, String day, def tz) {
    String offset = Date.parse("yyyy-MM-dd HH:mm", "${day} 12:00", tz).format("XXX", tz)
    def params = [
        uri        : "${REST_BASE}/code/${SYSTEM_KEY}/dynamicAction",
        headers    : authedHeaders(),
        body       : JsonOutput.toJson([
            ACTION       : "waterheaterUsageReportView",
            device_name  : state.deviceId,
            serial_number: state.serialNumber,
            start_date   : "${day}T00:00:00.999${offset}".toString(),
            end_date     : "${day}T23:59:59.999${offset}".toString(),
            usage_type   : k.usageType,
        ]),
        contentType: "application/json",
        timeout    : 15,
    ]
    Map result = [status: "failed", reason: "no response"]
    try {
        httpPost(params) { resp ->
            if (resp.status != 200) {
                result = [status: "failed", reason: "HTTP ${resp.status}".toString()]
            } else if (!resp.data?.success) {
                result = [status: "unsupported"]
            } else {
                def usage = resp.data.results?.get(k.resultKey)
                def points = usage?.data
                if (!(points instanceof List)) {
                    result = [status: "failed", reason: "no hourly data in the response"]
                } else {
                    def hours = [:]
                    points.each { p ->
                        def h = p?.name?.toString()
                        def v = p?.value
                        if (h?.isInteger() && v != null && v.toString().isNumber()) hours[h] = v.toString() as BigDecimal
                    }
                    result = [status: "ok", hours: hours, message: usage.message]
                }
            }
        }
    } catch (Exception e) {
        // A 401 included: the next poll logs in again, and the next hourly run retries
        result = [status: "failed", reason: e.message]
    }
    return result
}

// The unit a reading is in. The response message names it; without one, gas heaters
// are kBTU and everything else kWh, as in pyeconet. Readings keep the unit the app
// shows them in.
String usageUnit(String kind, String message) {
    def m = message?.toLowerCase() ?: ""
    if (kind == "water") return (m.contains("liter") || m.contains("litre")) ? "L" : "gal"
    if (m.contains("kbtu")) return "kBTU"
    if (m.contains("kwh"))  return "kWh"
    def t = state.genericType as String
    return (t == "gasWaterHeater" || t == "tanklessWaterHeater") ? "kBTU" : "kWh"
}

BigDecimal usageTotal(Collection values) {
    BigDecimal total = 0
    values.each { total += it as BigDecimal }
    return total.setScale(2, BigDecimal.ROUND_HALF_UP)
}

// An entry's name as the hour it ends, 1–24: "0" is the hour ending at midnight
int hourEnding(def name) {
    int h = name as int
    return h == 0 ? 24 : h
}

// The response message for the debug log: it carries HTML and line breaks
String plainMessage(def message) {
    def s = message?.toString()?.replaceAll(/<[^>]*>/, "")?.replaceAll(/\s+/, " ")?.trim()
    return s ?: "no message"
}

String describeHours(Map hours) {
    return hours ? hours.collect { h, v -> "${h}=${v}" }.join(", ") : "no readings"
}

void usageFailed(String kind, Map k, String reason) {
    // Once until it next works, not every hour
    if (!state[kind + "ErrorLogged"]) {
        state[kind + "ErrorLogged"] = true
        log.warn "${LOG_TAG}: couldn't read today's ${k.label} (${reason}). Trying again every hour."
    } else {
        logDebug "${k.label.capitalize()} still unavailable: ${reason}"
    }
}

// Determine the current mode display name from the equipment data.
// Handles all three device control styles (@ENABLED only, @MODE only, both).
def resolveModeDisplay(Map equip) {
    def supportsOnOff = equip["@ENABLED"] != null
    def supportsMode  = equip["@MODE"] != null
    def genericType   = equip["@TYPE"] as String

    // If device uses @ENABLED and it's currently off, short-circuit
    if (supportsOnOff && fieldValue(equip["@ENABLED"]) == 0) return "off"

    if (supportsMode) {
        def enumText  = enumTextOf(equip["@MODE"])
        def modeIndex = intField(equip["@MODE"])
        if (enumText && modeIndex != null && modeIndex < enumText.size()) {
            return modeTextToDisplay(enumText[modeIndex] as String, genericType)
        }
    }

    // No mode info — infer from device type
    if (!supportsMode) return inferredMode(genericType)
    return null
}

// The one heating mode of a heater with no @MODE, or what its ELECTRICGAS entry means.
String inferredMode(String genericType) {
    return (genericType == "gasWaterHeater" || genericType == "tanklessWaterHeater") ? "gas" : "electric"
}

// Build the list of supported mode display names from the device's own enumText.
def buildSupportedModes(Map equip) {
    def modes       = []
    def supportsMode  = equip["@MODE"] != null
    def supportsOnOff = equip["@ENABLED"] != null
    def genericType   = equip["@TYPE"] as String

    if (supportsMode) {
        enumTextOf(equip["@MODE"])?.each { text ->
            def display = modeTextToDisplay(text as String, genericType)
            if (display && !modes.contains(display)) modes << display
        }
    }
    // Without @MODE the heater has one heating mode, inferred from its type. It has to be
    // listed even when @ENABLED is present, or heat() and the mode list offer only "off".
    if (!supportsMode) modes << inferredMode(genericType)

    // OFF is controlled via @ENABLED, not enumText — add it explicitly if supported
    if (supportsOnOff && !modes.contains("off")) modes << "off"
    return modes ?: null
}

// Convert a raw @MODE enumText entry to a display name.
// The ELECTRICGAS firmware mode resolves to "electric" or "gas" based on device type.
def modeTextToDisplay(String text, String genericType) {
    if (!text) return null
    def key = text.trim().toUpperCase().replaceAll(/[ _\/]/, "")
    if (key == "ELECTRICGAS") return inferredMode(genericType)
    return ECONET_MODE_TO_DISPLAY[key]
}

// Parse hot water tank level from the @HOTWATER icon name.
// Icon names are somewhat whimsical — the percentages in the names don't match
// the actual levels the app displays, so we use the corrected values from pyeconet.
def parseHotWaterLevel(String icon) {
    if (!icon) return null
    if (icon.contains("hundread")) return 100  // API typo for "hundred"
    if (icon.contains("fourty"))   return 66   // app shows "2/3 full"
    if (icon.contains("ten"))      return 33   // app shows "1/3 full"
    if (icon.contains("empty") || icon.contains("zero")) return 0
    logDebug "Unknown @HOTWATER icon: ${icon}"
    return null
}

// ---------------------------------------------------------------------------
// Commands
// ---------------------------------------------------------------------------
// Switch capability
def on(ignored = null) {
    // Restore last known active mode; fall back to a type-appropriate default
    def mode = state.lastActiveMode as String
    if (!mode && (state.supportsOnOff as Boolean)) {
        // Nothing remembered: power on in whatever mode the unit is already set to,
        // rather than guessing a mode it might not offer
        warnIfOnVacation("on/off")
        if (publishCommand(["@ENABLED": 1])) sendEvent(name: "switch", value: "on")
        return
    }
    if (!mode) {
        def t = state.genericType as String
        mode = (t == "gasWaterHeater" || t == "tanklessWaterHeater") ? "gas" : "energy saving"
    }
    setWaterHeaterMode(mode)
}

def off(ignored = null) {
    setWaterHeaterMode("off")
}

def setHeatingSetpoint(temp) {
    logDebug "setHeatingSetpoint(${temp})"
    def t    = numberArg(temp, "setpoint")
    if (t == null) return
    def lo   = toDisplayTemp(state.setpointLow  as Integer ?: 90)
    def hi   = toDisplayTemp(state.setpointHigh as Integer ?: 140)
    def unit = tempUnitLabel()

    if (t < lo || t > hi) {
        log.error "EcoNet WH: setpoint ${t}${unit} out of range [${lo}–${hi}]"
        return
    }
    int tempF = setpointToFahrenheit(t, device.currentValue("heatingSetpoint")).intValue()
    if (!publishCommand(["@SETPOINT": tempF])) return
    // Report what was actually sent (whole °F), so the tile doesn't change again on the next poll
    sendEvent(name: "heatingSetpoint",    value: toDisplayTemp(tempF), unit: unit)
    sendEvent(name: "thermostatSetpoint", value: toDisplayTemp(tempF), unit: unit)
}

def setWaterHeaterMode(requested) {
    logDebug "setWaterHeaterMode(${requested})"
    def mode = choiceText(requested)
    if (!mode) { log.error "${LOG_TAG}: setWaterHeaterMode needs a mode"; return }
    if (mode != "vacation") warnIfOnVacation("mode")
    def payload = buildModePayload(mode)
    if (payload == null) return   // error already logged in buildModePayload
    if (!publishCommand(payload)) return
    sendEvent(name: "waterHeaterMode", value: mode)
    sendEvent(name: "switch",          value: (mode in INACTIVE_MODES) ? "off" : "on")
    def tMode = WH_MODE_TO_THERMOSTAT[mode]
    if (tMode) sendEvent(name: "thermostatMode", value: tMode)
    if (!(mode in INACTIVE_MODES)) state.lastActiveMode = mode
    if (mode == "vacation") state.vacationSent = true
}

def setAwayMode(mode) {
    logDebug "setAwayMode(${mode})"
    // Anything but exactly "away" used to set home, "Away" included
    Boolean away = awayArg(mode)
    if (away == null) return
    warnIfOnVacation("away mode")
    if (publishAway(away)) sendEvent(name: "awayMode", value: away ? "away" : "home")
}

// Vacation starts an Away event, and while it runs the heater ignores mode, on/off and
// away changes: a Gen 5 heat pump heater took vacation and a new setpoint from Hubitat,
// then ignored energy saving and home until the Rheem app ended it (2026-11-30).
// That heater reported the vacation as away with its mode unchanged, so the driver also
// remembers sending one until a poll shows the heater home again.
// The command is still sent, since other units may differ; this says why it won't stick.
private void warnIfOnVacation(String what) {
    if (device.currentValue("waterHeaterMode") != "vacation" && !state.vacationSent) return
    log.warn "${LOG_TAG}: the heater is on vacation, and it usually ignores ${what} changes until the vacation ends. " +
             "End it with Resume Schedule (needs live updates on) or in the Rheem app."
}

// ThermostatMode capability — maps RM thermostat modes to water heater modes.
// "heat" resolves to the best available heating mode on this device.
def setThermostatMode(requested) {
    logDebug "setThermostatMode(${requested})"
    def thermostatMode = choiceText(requested)
    def supported = (state.supportedModesList ?: []) as List
    switch (thermostatMode) {
        case "off":
            setWaterHeaterMode("off")
            break
        case "auto":
            setWaterHeaterMode("energy saving")
            break
        case "heat":
            if      (supported.contains("heat pump"))    setWaterHeaterMode("heat pump")
            else if (supported.contains("electric"))     setWaterHeaterMode("electric")
            else if (supported.contains("gas"))          setWaterHeaterMode("gas")
            else if (supported.contains("performance"))  setWaterHeaterMode("performance")
            else log.warn "EcoNet WH: no heat-equivalent mode available on this device"
            break
        case "emergency heat":
            if (supported.contains("high demand")) setWaterHeaterMode("high demand")
            else log.warn "EcoNet WH: 'high demand' mode not available on this device"
            break
        case "cool":
            log.warn "EcoNet WH: a water heater has no cooling mode — '${thermostatMode}' ignored"
            break
        default:
            log.warn "EcoNet WH: unsupported thermostat mode '${thermostatMode}'"
    }
}

// Commands that take no value accept one and ignore it, as Rule Machine makes it easy to
// add one (see "Command values" in the shared code).
def heat(ignored = null)          { setThermostatMode("heat") }
def auto(ignored = null)          { setThermostatMode("auto") }
def emergencyHeat(ignored = null) { setThermostatMode("emergency heat") }

// The ThermostatMode capability declares cool(), and a dashboard tile or rule can call
// it. Without a definition that call throws MissingMethodException.
def cool(ignored = null)          { setThermostatMode("cool") }

// The Thermostat dashboard tile works with a water heater (community post #58), but it
// also has cooling and fan controls, and a tap on one calls these. Without them it
// throws an error. Not declared commands: they only catch those calls.
def setCoolingSetpoint(ignored = null) {
    log.warn "${LOG_TAG}: a water heater has no cooling setpoint — ignored"
}
def setThermostatFanMode(ignored = null) {
    log.warn "${LOG_TAG}: a water heater has no fan — ignored"
}
def fanAuto(ignored = null)      { setThermostatFanMode() }
def fanOn(ignored = null)        { setThermostatFanMode() }
def fanCirculate(ignored = null) { setThermostatFanMode() }

// Build the MQTT payload for a mode change.
// Correctly handles all three device control styles and the ELECTRICGAS dual-mode entry.
def buildModePayload(String display) {
    def payload       = [:]
    def supportsOnOff = state.supportsOnOff as Boolean
    def supportsMode  = state.supportsMode  as Boolean
    def genericType   = state.genericType   as String
    def enumText      = state.modeEnumText  as List

    if (!supportsOnOff && !supportsMode) {
        log.error "EcoNet WH: device doesn't support mode/on-off changes"
        return null
    }

    // @ENABLED controls power on/off independently of mode
    if (supportsOnOff) {
        payload["@ENABLED"] = (display == "off") ? 0 : 1
    }

    // @MODE: find the matching index in the device's enumText.
    // Skip if we're just turning off and @ENABLED handles that.
    if (supportsMode && !(display == "off" && supportsOnOff)) {
        def idx = findModeIndex(enumText, display, genericType)
        if (idx != null) {
            payload["@MODE"] = idx
        } else {
            // Sending @ENABLED alone would turn the heater on in whatever mode it was last in
            // while reporting the one requested, so refuse a mode this unit doesn't offer.
            log.error "EcoNet WH: mode '${display}' not found in device modes: ${enumText}"
            return null
        }
    }

    return payload.isEmpty() ? null : payload
}

// Find the enumText index for a given display name, accounting for the ELECTRICGAS dual-mode entry.
def findModeIndex(List enumText, String display, String genericType) {
    if (!enumText) return null
    for (int i = 0; i < enumText.size(); i++) {
        if (modeTextToDisplay(enumText[i] as String, genericType) == display) return i
    }
    return null
}

// ===== BEGIN SHARED CODE (shared/EcoNetCommon.groovy) =====
// Generated by tools/build.py. Do not edit here: edit the shared file and rebuild.

// ---------------------------------------------------------------------------
// Code shared by the EcoNet Thermostat and Water Heater drivers: login and
// retry backoff, polling, unit selection, command publishing, and helpers.
//
// tools/build.py copies this file into both drivers, between the SHARED
// markers at the bottom of each. Edit it here, never inside a driver.
//
// The including driver provides:
//   imports   groovy.json.JsonOutput, groovy.transform.Field
//   @Fields   DRIVER_VERSION  — e.g. "0.4.0"
//             LOG_TAG         — log prefix: "EcoNet" / "EcoNet WH"
//             UNIT_NOUN       — "thermostat" / "water heater"
//             UNIT_TITLE      — "Thermostat" / "Water heater"
//             ROSTER_KEY      — state-variable stem: "thermostat" / "waterHeater"
//   methods   initialize()            — reset state, then call startSession()
//             List unitsIn(Map equip) — the units in one equipment record that
//                                       this driver controls ([] if none)
//             void applyUnit(Map equip) — cache unit details, publish attributes
//   attributes alertCount, scheduleStatus, wifiSignal, liveUpdateStatus — sent here
//   preference liveUpdates (bool)
// ---------------------------------------------------------------------------

@Field String REST_BASE     = "https://rheem.rheemconnect.com/api/v/1"
@Field String SYSTEM_KEY    = "e2e699cb0bb0bbb88fc8858cb5a401"
@Field String SYSTEM_SECRET = "E2E699CB0BE6C6FADDB1B0BC9A20"
@Field Integer LOGIN_RETRY_MIN = 120    // seconds; doubles with each failed login…
@Field Integer LOGIN_RETRY_MAX = 3600   // …up to this cap
@Field Integer POLL_FAILURE_ERROR_AFTER = 1800   // seconds of failed polls before it's logged as an error
@Field Integer COMMAND_CONFIRM_AFTER    = 45     // seconds a unit gets to report a command's change
@Field String  MQTT_BROKER              = "ssl://rheem.rheemconnect.com:1884"
@Field Integer LIVE_RETRY_MIN           = 30     // seconds; doubles after each failed connection…
@Field Integer LIVE_RETRY_MAX           = 900    // …up to this cap
@Field Integer RESUME_DIALOG_WINDOW     = 60     // seconds a resume's confirmation dialog is accepted for
@Field Integer MQTT_IDLE_SECONDS        = 60     // close a command-only connection after this long unused
@Field Integer LIVE_QUIET_SECONDS       = 180    // live updates this quiet when a poll finds a change: suspect…
@Field Integer LIVE_CHECK_AFTER         = 15     // …and reconnect if nothing arrives in this many seconds

// Fields that trigger an action rather than hold a setting, so there is nothing to
// compare afterwards
@Field List ACTION_FIELDS = ["@SCHEDULERESUME"]

// The selected unit's latest full record, for applying live updates, which carry only
// the fields that changed. Memory only: the next poll fills it again after a restart.
@Field static java.util.concurrent.ConcurrentHashMap LIVE_RECORDS = new java.util.concurrent.ConcurrentHashMap()

// When each device's live connection last delivered anything, for noticing one that
// stays connected but goes quiet. Memory only, like LIVE_RECORDS.
@Field static java.util.concurrent.ConcurrentHashMap LIVE_HEARD_AT = new java.util.concurrent.ConcurrentHashMap()

// Settings Rheem sends over live updates the moment they change. A poll that finds one
// changed when live updates have said nothing means the connection has gone quiet.
// Not the schedule status: its override end time is known to differ between the two.
@Field List LIVE_WATCHED_FIELDS = ["@SETPOINT", "@HEATSETPOINT", "@COOLSETPOINT", "@MODE", "@AWAY", "@ENABLED", "@FANSPEED"]

// Plain words for the fields commands change, for the "didn't take effect" warning
@Field Map FIELD_WORDS = [
    "@AWAY": "away mode", "@MODE": "mode", "@ENABLED": "on/off", "@SETPOINT": "setpoint",
    "@HEATSETPOINT": "heating setpoint", "@COOLSETPOINT": "cooling setpoint",
    "@FANSPEED": "fan speed", "@FANMODE": "fan mode", "@DEHUMSETPOINT": "dehumidifier setpoint",
]

// ---------------------------------------------------------------------------
// Lifecycle
// ---------------------------------------------------------------------------
def installed() {
    logDebug "Driver installed"
    // A new device follows the hub's temperature scale. Existing devices keep theirs:
    // installed() only runs once, when the device is created.
    def scale = location?.temperatureScale
    if (!settings.tempUnit && scale in ["F", "C"]) device.updateSetting("tempUnit", [value: scale, type: "enum"])
    initialize()
}

def updated() {
    logDebug "Driver updated — re-initializing"
    unschedule()
    liveDisconnect()   // closes any MQTT connection; new credentials mean a new session token
    if (settings.logEnable) runIn(1800, "logsOff")
    initialize()
}

/** Called by each driver's initialize() once its state is reset. */
void startSession() {
    device.updateDataValue("driverVersion", DRIVER_VERSION)
    // A freshly created device has no credentials yet, and nothing prompts the user
    // for them — say where they go rather than sitting silent with no data.
    if (!settings.email || !settings.password) {
        log.warn "${LOG_TAG}: no credentials set. Open this device's Preferences tab, enter the EcoNet email and " +
                 "password you use in the Rheem app, and click Save Preferences. There is no separate login prompt."
        return
    }
    schedulePoll()
    if (!settings.liveUpdates) {
        liveDisconnect()
        sendEvent(name: "liveUpdateStatus", value: "off")
    }
    login()
}

def uninstalled() {
    liveDisconnect()
}

def refresh(ignored = null) {
    if (state.userToken) {
        fetchEquipment()
        return
    }
    // A rule calling refresh() on a timer must not undo the backoff: with a rejected
    // password that would retry it every minute against the account the Rheem app uses.
    if (loginBackoffActive()) {
        int wait = (((state.loginRetryAt as Long) - now()) / 1000) as int
        log.info "${LOG_TAG}: not logged in — the next login attempt is in ${describeDelay(wait)}. " +
                 "Save Preferences on this device to retry now."
        return
    }
    login()
}

// ---------------------------------------------------------------------------
// Authentication  ——  POST /user/auth
// ---------------------------------------------------------------------------
def login() {
    if (!settings.email || !settings.password) {
        log.warn "${LOG_TAG}: no credentials set — enter your EcoNet email and password on this device's Preferences tab."
        return
    }
    logDebug "Authenticating as ${maskEmail(settings.email)}"
    def params = [
        uri        : "${REST_BASE}/user/auth",
        headers    : baseHeaders(),
        body       : JsonOutput.toJson([email: settings.email, password: settings.password]),
        contentType: "application/json",
        timeout    : 15,
    ]
    try {
        httpPost(params) { resp ->
            if (resp.status == 200) {
                def data = resp.data
                if (data?.options?.success) {
                    state.userToken = data.user_token
                    state.accountId = data.options.account_id
                    state.loginAt   = now()
                    clearLoginBackoff()
                    logDebug "Login OK — account ${maskId(state.accountId)}"
                    fetchEquipment()
                } else {
                    loginRejected(data?.options?.message as String)
                }
            } else {
                int delay = scheduleLoginRetry(false)
                log.error "${LOG_TAG} login HTTP ${resp.status} — retrying in ${describeDelay(delay)}"
            }
        }
    } catch (Exception e) {
        def status = httpErrorStatus(e)
        if (status == 401 || status == 403) {
            loginRejected("HTTP ${status}")
        } else {
            int delay = scheduleLoginRetry(false)
            log.error "${LOG_TAG} login exception: ${e.message} — retrying in ${describeDelay(delay)}"
        }
    }
}

// ---------------------------------------------------------------------------
// Login retry backoff
//
// A failed login schedules the next attempt with a doubling delay — 2, 4, 8 …
// minutes, capped at an hour — and polls don't log in while one is pending.
// Without this, an outage or a mistyped password meant a failed login on every
// poll indefinitely. Rejected credentials go straight to the cap: repeating a bad
// password risks locking the account the Rheem app also uses. Saving Preferences
// re-initializes and clears all of it.
// ---------------------------------------------------------------------------
int scheduleLoginRetry(boolean rejected) {
    int failures = ((state.loginFailures ?: 0) as Integer) + 1
    state.loginFailures = failures
    int delay = rejected ? LOGIN_RETRY_MAX
                         : Math.min(LOGIN_RETRY_MIN * (1 << Math.min(failures - 1, 5)), LOGIN_RETRY_MAX)
    state.loginRetryAt = now() + delay * 1000L
    runIn(delay, "login")
    return delay
}

void loginRejected(String reason) {
    int delay = scheduleLoginRetry(true)
    log.error "${LOG_TAG} login rejected (${reason ?: 'no reason given'}). Check the EcoNet email and password on this " +
              "device's Preferences tab and click Save Preferences, which retries immediately. " +
              "Otherwise the next attempt is in ${describeDelay(delay)}."
}

void clearLoginBackoff() {
    state.remove("loginFailures")
    state.remove("loginRetryAt")
}

boolean loginBackoffActive() {
    return state.loginRetryAt && now() < (state.loginRetryAt as Long)
}

String describeDelay(int seconds) {
    if (seconds >= 3600) return "1 hour"
    int minutes = Math.max(1, Math.ceil(seconds / 60.0) as int)
    return minutes == 1 ? "1 minute" : "${minutes} minutes"
}

String describeDuration(int seconds) {
    int minutes = Math.max(1, Math.round(seconds / 60.0) as int)
    if (minutes < 120) return minutes == 1 ? "1 minute" : "${minutes} minutes"
    return "${Math.round(minutes / 60.0) as int} hours"
}

// A 401 means the session token expired: log in again — unless we only just did, in
// which case the new token is being refused too and retrying at once would loop.
void handleUnauthorized(String context) {
    state.userToken = null
    if (state.loginAt && now() - (state.loginAt as Long) < 60000) {
        int delay = scheduleLoginRetry(false)
        log.error "${LOG_TAG} ${context}: new session refused — retrying login in ${describeDelay(delay)}"
    } else {
        log.warn "${LOG_TAG} ${context}: session expired — re-authenticating"
        login()
    }
}

// Hubitat's httpPost throws for non-2xx responses instead of calling the closure,
// so the status code has to be read from the exception.
Integer httpErrorStatus(Exception e) {
    return (e instanceof groovyx.net.http.HttpResponseException) ? e.statusCode : null
}

// ---------------------------------------------------------------------------
// Fetch equipment  ——  POST /code/{systemKey}/getUserDataForApp
// ---------------------------------------------------------------------------
def fetchEquipment() {
    // An update through HPM or Import replaces the code without running updated(), so
    // the version under Data would otherwise stay at the old one until Save Preferences
    if (device.getDataValue("driverVersion") != DRIVER_VERSION) device.updateDataValue("driverVersion", DRIVER_VERSION)
    if (!state.userToken) {
        // After a failed login a retry is already scheduled — don't add an attempt on every poll
        if (!loginBackoffActive()) login()
        return
    }

    def params = [
        uri        : "${REST_BASE}/code/${SYSTEM_KEY}/getUserDataForApp",
        headers    : authedHeaders(),
        body       : JsonOutput.toJson([resource: "friedrich"]),
        contentType: "application/json",
        timeout    : 15,
    ]
    try {
        httpPost(params) { resp ->
            if (resp.status == 200) {
                def data = resp.data
                if (data?.success) {
                    pollSucceeded()
                    readLocations(data.results?.locations)
                } else {
                    pollFailed("EcoNet returned success=false")
                }
            } else if (resp.status == 401) {
                handleUnauthorized("poll")
            } else {
                pollFailed("HTTP ${resp.status}")
            }
        }
    } catch (Exception e) {
        if (httpErrorStatus(e) == 401) handleUnauthorized("poll")
        else pollFailed(e.message)
    }
}

// ---------------------------------------------------------------------------
// Failed polls
//
// Timeouts, DNS failures and the odd 400 come and go, and the next poll is the
// retry. Logging each one as an error made a ten-minute blip look like ten
// faults, so a run of failures logs one warning when it starts and one line when
// it ends, and becomes an error only if it lasts half an hour.
// ---------------------------------------------------------------------------
void pollFailed(String reason) {
    int failures = ((state.pollFailures ?: 0) as Integer) + 1
    state.pollFailures = failures
    if (failures == 1) {
        state.pollFailingSince = now()
        log.warn "${LOG_TAG}: couldn't reach EcoNet (${reason}). Keeping the last readings and trying again at the next poll."
        return
    }
    int seconds = ((now() - (state.pollFailingSince as Long)) / 1000) as int
    if (seconds >= POLL_FAILURE_ERROR_AFTER && !state.pollFailureReported) {
        state.pollFailureReported = true
        log.error "${LOG_TAG}: still can't reach EcoNet after ${describeDuration(seconds)} (${reason}). Readings are " +
                  "out of date. Check the hub's internet connection; if that's fine, EcoNet itself may be down."
    } else {
        logDebug "Poll failed again (${failures} in a row): ${reason}"
    }
}

void pollSucceeded() {
    if (!state.pollFailures) return
    int failures = state.pollFailures as Integer
    int seconds  = ((now() - (state.pollFailingSince as Long)) / 1000) as int
    log.info "${LOG_TAG}: reaching EcoNet again after ${failures} failed poll${failures == 1 ? '' : 's'} " +
             "over ${describeDuration(seconds)}."
    state.remove("pollFailures")
    state.remove("pollFailingSince")
    state.remove("pollFailureReported")
}

// A unit sending something the driver can't read is a bug to report, not a network
// failure: inside the poll's error handling it used to look like "couldn't reach
// EcoNet". Say what it is, once per kind of error, and keep the last readings.
void readLocations(def locations) {
    try {
        parseLocations((locations instanceof List) ? locations as List : [])
        state.remove("readErrorLogged")
    } catch (Exception e) {
        def what = "${e.class.simpleName}: ${e.message}".toString()
        if (state.readErrorLogged != what) {
            state.readErrorLogged = what
            log.error "${LOG_TAG}: couldn't read this ${UNIT_NOUN}'s data (${scrub(what)}). Please report this in the " +
                      "community thread with a debug log — the device keeps its last readings meanwhile."
        }
    }
}

// ---------------------------------------------------------------------------
// Parse location/equipment response and select this device's unit
//
// The selection rules exist to prevent one failure: a device silently
// controlling the wrong unit. A unit is pinned by unitId(), never by list
// position; a guess is never persisted; and a selection that can't be
// honoured controls nothing at all.
// ---------------------------------------------------------------------------
void parseLocations(List locations) {
    def units       = []
    def places      = []   // parallel to units: location name for each, may be null
    def locationIds = []   // parallel to units: away mode is set on the location, not the unit
    def unavailable = []   // units the API flags with an error
    locations.each { loc ->
        def place = loc?.name ?: loc?.location_name
        // NOTE: "equiptments" is a typo in the actual API response
        loc?.equiptments?.each { equip ->
            def mine = unitsIn(equip)
            if (!mine) return
            if (equip?.error) {
                unavailable.addAll(mine)
            } else {
                mine.each { unit ->
                    units  << unit
                    places << place
                    locationIds << loc?.location_id
                }
            }
        }
    }

    // The pinned unit is on the account but reporting an error — usually offline. Say
    // that, rather than "no unit has this serial", and keep its identity: it is still
    // the right unit, and it will be back.
    def down = unavailable.find { selectionMatches(it) }
    if (down) {
        reportUnavailable(down)
        return
    }

    if (units.isEmpty()) {
        log.warn "${LOG_TAG}: no ${UNIT_NOUN}s found in account"
        return
    }

    publishRoster(units, places)

    int idx = resolveIndex(units)
    if (idx < 0) {
        // An explicit selection couldn't be honoured — never guess. Drop the cached
        // identity too, so queued commands can't still reach the previous unit.
        state.remove("deviceId")
        state.remove("serialNumber")
        state.remove("locationId")
        return
    }

    def equip = units[idx]
    logDebug "${UNIT_TITLE}: ${unitName(equip)}, device id ${maskId(equip.device_name)}, serial ${maskId(equip.serial_number)}"

    if (!state.rosterLogged) {
        state.rosterLogged = true
        def where = units.size() == 1 ? "the ${ROSTER_KEY}0 state variable"
                                      : "the ${ROSTER_KEY}0…${ROSTER_KEY}${units.size() - 1} state variables"
        log.info "${LOG_TAG}: ${units.size()} ${UNIT_NOUN}${units.size() == 1 ? '' : 's'} on this account — listed in " +
                 "${where}, under State Variables on the device's Commands tab."
        if (units.size() > 1) {
            log.info "${LOG_TAG}: this Hubitat device controls ${unitName(equip)} (${ROSTER_KEY}${idx}). Every other " +
                     "${UNIT_NOUN} needs its own Hubitat device using this same driver, with that unit's serial " +
                     "number set in its preferences."
        }
    }

    state.deviceId     = equip.device_name
    state.serialNumber = equip.serial_number
    state.locationId   = locationIds[idx]
    checkLiveMissedChange(LIVE_RECORDS[device.id.toString()] as Map, equip)
    LIVE_RECORDS[device.id.toString()] = copyRecord(equip)
    // Live updates connect once a unit is selected, since updates are matched to it.
    // After that the poll is the chance to notice a connection that dropped without
    // saying so, or one still using a session token that has since been replaced.
    if (settings.liveUpdates && state.userToken && !state.liveRetryAt &&
            (!liveIsConnected() || state.liveToken != state.userToken)) liveConnect()

    if (state.unavailableLogged) {
        state.remove("unavailableLogged")
        log.info "${LOG_TAG}: ${UNIT_NOUN} ${maskId(unitId(equip))} is reporting normally again."
    }
    if (!state.fieldsLogged) {
        state.fieldsLogged = true
        logFields(equip)
    }
    applyUnit(equip)
    applyCommonAttributes(equip)
    checkCommandApplied(equip)
}

// Attributes every EcoNet unit may report, thermostat or water heater
void applyCommonAttributes(Map equip) {
    // Active alerts, as a count. The app shows their text, which the API doesn't send.
    def alerts = equip["@ALERTCOUNT"]
    if (alerts != null && alerts.toString().isInteger()) sendEvent(name: "alertCount", value: alerts as Integer)

    // Wi-Fi signal strength comes only with live updates; the REST poll never has it
    def signal = fieldValue(equip["@SIGNAL"])
    if (signal != null && signal.toString().isInteger()) sendEvent(name: "wifiSignal", value: signal as Integer, unit: "dBm")

    // The unit's own schedule: "Following Schedule" or "Schedule overridden" where it
    // has one. Empty means no schedule, and an empty event would be dropped.
    def schedule = equip["@SCHEDULESTATUS"]
    if (schedule instanceof Map) schedule = schedule.value
    // An override arrives as "Schedule overridden\n Until 02:13 AM": one line, as a
    // sentence ("Schedule overridden until 02:13 AM"), reads better on a tile
    if (schedule != null) sendEvent(name: "scheduleStatus",
        value: schedule.toString().replaceAll(/\s+/, " ").trim().replaceAll(/ Until\b/, " until") ?: "none")
}

// Once a session, at debug level: every field this unit reports and its value, so a
// new unit can be checked against the app and its other fields understood. The
// unit's name is left out, and any identifier inside a value is masked, because
// people paste these logs into the forum.
void logFields(Map equip) {
    def fields = equip.keySet().findAll { it.toString().startsWith("@") }.sort()
    logDebug "Fields reported: ${fields}"
    def ids = [equip.serial_number, equip.device_name, state.accountId, state.locationId].findAll { it }*.toString()
    fields.findAll { it != "@NAME" }.each { k ->
        def text = JsonOutput.toJson(equip[k])
        ids.each { id -> text = text.replace(id, maskId(id)) }
        logDebug "Field ${k} = ${text}"
    }
}

// ---------------------------------------------------------------------------
// Live updates (optional)
//
// The Rheem app gets changes the moment they happen over MQTT, from the same
// broker commands go through. With the liveUpdates preference on, the driver
// subscribes too (as pyeconet does: TLS on port 1884, the session token as user
// name, the system key as password) and applies each update as it arrives.
// Updates carry only the fields that changed, so they are merged into the last
// full record from a poll. Polling carries on regardless: it is what selects the
// unit and fills the record, and it is the fallback if the connection drops.
// ---------------------------------------------------------------------------
void liveConnect() {
    if (!settings.liveUpdates || !state.userToken || !state.accountId) return
    state.remove("liveRetryAt")
    state.remove("liveCheckAt")
    try {
        if (liveIsConnected()) interfaces.mqtt.disconnect()
        interfaces.mqtt.connect(MQTT_BROKER, "hubitat_${device.id}_${now()}".toString(),
                                state.userToken as String, SYSTEM_KEY)
        interfaces.mqtt.subscribe("user/${state.accountId}/device/reported".toString())
        state.liveToken = state.userToken
        liveConnected()
    } catch (Exception e) {
        liveFailed(e.message)
    }
}

void liveDisconnect() {
    unschedule("liveConnect")
    state.remove("liveRetryAt")
    state.remove("liveCheckAt")
    state.remove("mqttTokenHash")
    try {
        if (liveIsConnected()) interfaces.mqtt.disconnect()
    } catch (Exception e) {
        logDebug "Live updates: disconnect failed: ${e.message}"
    }
}

boolean liveIsConnected() {
    try {
        return interfaces.mqtt.isConnected()
    } catch (Exception e) {
        return false
    }
}

void liveConnected() {
    LIVE_HEARD_AT[device.id.toString()] = now()
    sendEvent(name: "liveUpdateStatus", value: "connected")
    state.remove("liveFailures")
    if (state.liveDownLogged) {
        state.remove("liveDownLogged")
        log.info "${LOG_TAG}: live updates reconnected."
    } else if (!state.liveUpLogged) {
        state.liveUpLogged = true
        log.info "${LOG_TAG}: live updates connected — changes now show up as they happen."
    }
}

void liveFailed(String reason) {
    int failures = ((state.liveFailures ?: 0) as Integer) + 1
    state.liveFailures = failures
    int delay = Math.min(LIVE_RETRY_MIN * (1 << Math.min(failures - 1, 5)), LIVE_RETRY_MAX)
    state.liveRetryAt = now() + delay * 1000L
    runIn(delay, "liveConnect")
    sendEvent(name: "liveUpdateStatus", value: "reconnecting")
    // Once per outage; polling keeps the device current meanwhile
    if (!state.liveDownLogged) {
        state.liveDownLogged = true
        log.warn "${LOG_TAG}: live updates disconnected (${reason}). Polling keeps the device up to date; " +
                 "trying to reconnect, next in ${describeDelay(delay)}."
    } else {
        logDebug "Live updates: still disconnected (${reason}), next try in ${describeDelay(delay)}"
    }
}

// A connection can stay up while delivering nothing: on a real thermostat (2026-12-04)
// it went quiet for 40 minutes with the hub still reporting it connected, and two
// changes made in the Rheem app arrived only with the polls. Hubitat says nothing in
// that case, so the poll checks: if it finds a watched setting changed and live updates
// have been quiet for a while, the update may simply be on its way, so it waits a few
// seconds, and reconnects if still nothing has arrived. A false alarm costs a reconnect.
void checkLiveMissedChange(Map previous, Map equip) {
    if (previous == null || !settings.liveUpdates || !liveIsConnected() || state.liveCheckAt) return
    def missed = LIVE_WATCHED_FIELDS.findAll { k ->
        previous.containsKey(k) && equip.containsKey(k) && fieldValue(previous[k]) != fieldValue(equip[k])
    }
    if (!missed) return
    Long heard = LIVE_HEARD_AT[device.id.toString()] as Long
    if (heard != null && now() - heard < LIVE_QUIET_SECONDS * 1000L) return
    state.liveCheckAt = now()
    logDebug "Live updates: the poll found ${missed.join(', ')} changed and nothing has arrived live; checking again in ${LIVE_CHECK_AFTER} s"
    runIn(LIVE_CHECK_AFTER, "liveQuietCheck")
}

void liveQuietCheck() {
    Long since = state.liveCheckAt as Long
    state.remove("liveCheckAt")
    if (since == null || !settings.liveUpdates) return
    Long heard = LIVE_HEARD_AT[device.id.toString()] as Long
    if (heard != null && heard >= since) return
    log.info "${LOG_TAG}: live updates had stopped arriving although the connection was up, so it was reopened."
    liveConnect()
}

/** Hubitat reports the MQTT connection's state changes here. */
def mqttClientStatus(String status) {
    logDebug "MQTT: ${status}"
    if (!settings.liveUpdates) return
    def s = status?.toLowerCase() ?: ""
    if (!(s.startsWith("error") || s.contains("lost") || s.contains("disconnect"))) return
    // A late report of a connection the driver itself replaced (a new session token
    // means disconnect, then connect) is not an outage
    if (liveIsConnected()) {
        logDebug "Live updates: '${status}' while connected — ignored"
        return
    }
    liveFailed(status)
}

/** Hubitat delivers each MQTT message here. */
def parse(String description) {
    LIVE_HEARD_AT[device.id.toString()] = now()   // anything at all shows the connection is delivering
    def msg = interfaces.mqtt.parseMessage(description)
    applyLiveUpdate(msg?.payload as String)
}

void applyLiveUpdate(String payload) {
    def update
    try {
        update = new groovy.json.JsonSlurper().parseText(payload ?: "")
    } catch (Exception e) {
        logDebug "Live updates: unreadable message skipped"
        return
    }
    if (!(update instanceof Map) || !state.deviceId) return
    if (update.device_name?.toString() != state.deviceId?.toString()) return   // another unit on the account
    if (update.dialog != null) {
        confirmDialog(update.dialog)
        return
    }
    def record = LIVE_RECORDS[device.id.toString()] as Map
    if (record == null) return   // nothing to merge into until a poll has run
    if (onlyOverrideTimeDiffers(record["@SCHEDULESTATUS"], update["@SCHEDULESTATUS"])) update.remove("@SCHEDULESTATUS")
    def changed = mergeUpdate(record, update)
    if (!changed) return
    logDebug "Live update: ${scrub(JsonOutput.toJson(changed))}"
    applyUnit(record)
    applyCommonAttributes(record)
    checkCommandApplied(record)
}

// ---------------------------------------------------------------------------
// Resume schedule
//
// Cancels a manual override, away or vacation included, and returns the unit to its
// own schedule — the app's "Resume" button. From pyeconet, where it was observed on
// real hardware: the command is {"@SCHEDULERESUME": "resume"}, and ending an Away
// event doesn't apply at once — the cloud sends a confirmation dialog ("Continuing
// will end Away Event") over MQTT and waits for its message to be sent back. That
// only arrives with live updates on, and it is accepted only while a resume this
// driver sent is outstanding, never any dialog that happens along.
//
// The command takes no parameter, but Rule Machine makes it easy to add one to a
// custom action, and resumeSchedule("resume") then failed before the driver ran
// (MissingMethodException, community post #58, 2026-12-12). Any argument is ignored.
// ---------------------------------------------------------------------------
def resumeSchedule(ignored = null) {
    logDebug "resumeSchedule()"
    if (device.currentValue("scheduleStatus") == null) {
        log.error "${LOG_TAG}: this ${UNIT_NOUN} doesn't report a schedule, so there's nothing to resume"
        return
    }
    if (!publishCommand(["@SCHEDULERESUME": "resume"])) return
    state.resumeSentAt = now()
    if (!settings.liveUpdates) {
        logDebug "Resume sent. Ending an Away event also needs EcoNet's confirmation, which only arrives with live updates on."
    }
}

void confirmDialog(def dialog) {
    def message = (dialog instanceof Map) ? dialog.message : null
    def sent = state.resumeSentAt as Long
    if (sent && now() - sent <= RESUME_DIALOG_WINDOW * 1000L && message instanceof Map) {
        state.remove("resumeSentAt")
        logDebug "Live updates: confirming EcoNet's dialog for the resume just sent"
        publishCommand(message as Map)
    } else {
        logDebug "Live updates: confirmation dialog from EcoNet not accepted: ${scrub(JsonOutput.toJson(dialog))}"
    }
}

// Two presses a minute apart start two overrides, and the live stream keeps resending
// the first one's end time while the poll and the app show the second (seen on a real
// thermostat, 2026-12-04): the tile flipped between the two every couple of minutes.
// So a live update that changes only an override's end time is left to the poll; one
// that starts or ends an override still shows at once.
boolean onlyOverrideTimeDiffers(def current, def incoming) {
    if (current instanceof Map) current = current.value
    if (incoming instanceof Map) incoming = incoming.value
    if (current == null || incoming == null) return false
    def strip = { it.toString().replaceAll(/(?i)\buntil\b.*/, "").replaceAll(/\s+/, " ").trim() }
    def same = { it.toString().replaceAll(/\s+/, " ").trim() }
    return (current.toString() =~ /(?i)\buntil\b/).find() && (incoming.toString() =~ /(?i)\buntil\b/).find() &&
        same(current) != same(incoming) && strip(current) == strip(incoming)
}

/** Merge an update's fields into a record, as pyeconet does. Returns what changed. */
Map mergeUpdate(Map record, Map update) {
    def changed = [:]
    update.each { k, v ->
        def key = k.toString()
        if (!key.startsWith("@")) return
        def current = record[key]
        if (v instanceof Map) {
            if (!(current instanceof Map)) { current = [:]; record[key] = current }
            current.putAll(v as Map)
        } else if (current instanceof Map && current.containsKey("value")) {
            current.value = v
        } else {
            record[key] = v
        }
        changed[key] = v
    }
    return changed
}

Map copyRecord(Map equip) {
    return new groovy.json.JsonSlurper().parseText(JsonOutput.toJson(equip)) as Map
}

/** Mask the account and unit identifiers anywhere in a piece of text, for the log. */
String scrub(String text) {
    def out = text ?: ""
    [state.serialNumber, state.deviceId, state.accountId, state.locationId].findAll { it }*.toString().each { id ->
        out = out.replace(id, maskId(id))
    }
    return out
}

// ---------------------------------------------------------------------------
// Did the command take effect?
//
// Rheem accepting a command only means it reached the cloud. Some units ignore
// some settings, or are sent something they don't act on. The driver shows a command's result straight away, so without this
// the tile would quietly flip back on the next poll. Each command's fields are
// remembered, and the polls after it compare them with what the unit reports.
// ---------------------------------------------------------------------------
void expectCommand(Map fields) {
    state.expected = [fields: fields, at: now(), rechecked: false]
}

void checkCommandApplied(Map equip) {
    def expected = state.expected as Map
    if (!expected) return
    def pending = (expected.fields as Map).findAll { k, v -> fieldValue(equip[k])?.toString() != v?.toString() }
    if (!pending) {
        state.remove("expected")
        return
    }
    int seconds = ((now() - (expected.at as Long)) / 1000) as int
    if (seconds < COMMAND_CONFIRM_AFTER) {
        // Too soon to call: look again once the unit has had time
        if (!expected.rechecked) {
            expected.rechecked = true
            state.expected = expected
            runIn(COMMAND_CONFIRM_AFTER + 15, "fetchEquipment")
        }
        return
    }
    def what = pending.keySet().collect { FIELD_WORDS[it] ?: it }.unique().join(" and ")
    log.warn "${LOG_TAG}: the ${UNIT_NOUN} didn't take the change to ${what}. Rheem accepted the command, but " +
             "${seconds} seconds later the ${UNIT_NOUN} still reports the old setting, so the device shows that instead. " +
             "Some units ignore some settings."
    state.remove("expected")
}

// A field's current value, whether the API sends it bare or as {value: …}
def fieldValue(def field) {
    return (field instanceof Map) ? field.value : field
}

// Readers for structured fields that tolerate any shape: units nobody has tested
// may send a bare value, an empty string or an empty map where a record is expected.
Map constraintsOf(def field) {
    return (field instanceof Map && field.constraints instanceof Map) ? field.constraints as Map : null
}

List enumTextOf(def field) {
    def texts = constraintsOf(field)?.enumText
    return (texts instanceof List) ? texts as List : null
}

/** A field's value as a whole number, or null when it isn't a number. */
Integer intField(def field) {
    def v = fieldValue(field)
    if (v == null || v instanceof Boolean) return null
    def s = v.toString().trim()
    if (s.isInteger()) return s as Integer
    if (s.isNumber()) return (s as BigDecimal).setScale(0, BigDecimal.ROUND_HALF_UP).intValue()
    return null
}

/** True when the serial preference picks out this unit, by the same rule resolveIndex() uses. */
boolean selectionMatches(def equip) {
    def wanted = normalizeSerial(settings.deviceSerial?.trim())
    def id     = normalizeSerial(unitId(equip))
    return wanted && id && (id == wanted || (id.length() >= 6 && wanted.contains(id)))
}

void reportUnavailable(def equip) {
    sendEvent(name: "online", value: "false")
    // Once per outage, not once per poll
    if (!state.unavailableLogged) {
        state.unavailableLogged = true
        log.warn "${LOG_TAG}: ${UNIT_NOUN} ${maskId(unitId(equip))} is reporting an error to EcoNet (${equip.error}) — " +
                 "usually it is offline. Showing it as offline and skipping updates until it recovers."
    }
}

/**
 * Publish one state variable per discovered unit — thermostat0, thermostat1, …
 *
 * One unit per variable is deliberate. Hubitat renders a list-valued state variable
 * as a single row, so a combined list invites the user to copy every unit at once;
 * a row per unit makes "copy the one you want" unambiguous. These rows hold the full
 * serial on purpose: they are where the user copies it from. Logs only ever show
 * the last few characters (maskId), because logs get pasted into public threads.
 */
void publishRoster(List found, List places) {
    found.eachWithIndex { u, i ->
        def where = places[i] ? " @ ${places[i]}" : ""
        state["${ROSTER_KEY}${i}".toString()] = "${unitName(u)}${where} — ${unitId(u)}".toString()
    }

    // Drop rows left over from units no longer on the account
    for (int i = found.size(); i < 64; i++) {
        def key = "${ROSTER_KEY}${i}".toString()
        if (state[key] == null) break
        state.remove(key)
    }
}

/**
 * The identifier a device is pinned to: the unit's serial number, or its ClearBlade
 * device id when it doesn't report one. Zoning devices in particular may have no
 * serial, and every entry has a device id, so this always yields something stable.
 */
String unitId(def equip) {
    return (equip?.serial_number ?: equip?.device_name)?.toString()
}

String unitName(def equip) {
    def name = equip ? fieldValue(equip["@NAME"]) : null
    return (name ?: equip?.device_name ?: "unnamed").toString()
}

/** Strip punctuation and case so "03-01-A2", "03:01:a2" and "0301a2" all compare equal. */
String normalizeSerial(def s) {
    return s?.toString()?.replaceAll(/[^A-Za-z0-9]/, "")?.toLowerCase()
}

/**
 * Decide which discovered unit this device controls.
 *
 * Returns -1 when a serial number was configured but could not be honoured. The
 * caller must then do nothing at all: a selection the user made explicitly must
 * never silently degrade into "whichever unit happens to be first".
 */
int resolveIndex(List found) {
    def wanted = settings.deviceSerial?.trim()
    if (!wanted) return adoptSelection(found)

    def wantNorm = normalizeSerial(wanted)
    def exact    = []
    def inside   = []
    found.eachWithIndex { u, i ->
        def n = normalizeSerial(unitId(u))
        if (!n) return
        if (n == wantNorm) exact << i
        // Or the identifier found inside a whole row pasted in. Length-guarded so a
        // short id can't match by coincidence.
        else if (n.length() >= 6 && wantNorm.contains(n)) inside << i
    }
    // An exact match wins outright. Otherwise a zone whose id is its parent's serial
    // plus a suffix would also "contain" the parent, and pinning the zone would fail.
    def hits = exact ?: inside

    if (hits.size() == 1) return hits[0] as int

    String stop = "Not controlling any ${UNIT_NOUN} until this is corrected."
    if (hits.size() > 1) {
        log.error "${LOG_TAG}: the serial number preference matches ${hits.size()} ${UNIT_NOUN}s — enter one serial " +
                  "number only, not the contents of several rows. ${stop}"
        return -1
    }

    // Nothing matched. Name the problem precisely rather than making the user guess.
    def named = found.findIndexOf { u -> unitName(u).trim().equalsIgnoreCase(wanted) }
    if (named >= 0) {
        log.error "${LOG_TAG}: '${wanted}' is a ${UNIT_NOUN}'s name, not its serial number. Copy the serial number " +
                  "from the ${ROSTER_KEY}${named} state variable instead. ${stop}"
    } else {
        log.error "${LOG_TAG}: no ${UNIT_NOUN} on this account has the serial number set in this device's preferences " +
                  "(ending ${maskId(wanted)}). Check the ${ROSTER_KEY}0…${ROSTER_KEY}${found.size() - 1} state " +
                  "variables, under State Variables on the device's Commands tab. ${stop}"
    }
    return -1
}

/**
 * Nothing is pinned yet. Choose a unit and, where the choice isn't a guess, write
 * its identifier into the serial preference so the device stays pinned.
 *
 * Two cases reach here:
 *   - Upgrade from 0.1.x, which selected by an index preference. That input is gone,
 *     but Hubitat keeps the saved value, so it is read once, turned into a serial,
 *     and then deleted. The user's choice is preserved and they never see the index again.
 *   - A new install. With one unit on the account there's nothing to choose, so pin
 *     it. With several, pick the first but don't persist it — that would be writing
 *     a guess into the user's configuration.
 */
int adoptSelection(List found) {
    def legacyIndex = settings.deviceIndex
    int idx = 0

    if (legacyIndex != null) {
        idx = legacyIndex as int
        if (idx < 0 || idx >= found.size()) {
            log.warn "${LOG_TAG}: saved ${UNIT_NOUN} index ${idx} is out of range (${found.size()} found) — using the first"
            idx = 0
        }
    }

    if (legacyIndex != null || found.size() == 1) {
        def id = unitId(found[idx])
        if (id) {
            device.updateSetting("deviceSerial", [value: id, type: "text"])
            if (legacyIndex != null) {
                device.removeSetting("deviceIndex")
                log.info "${LOG_TAG}: upgraded — this device used ${UNIT_NOUN} index ${idx} and is now pinned to " +
                         "serial ${maskId(id)}. The index preference has been retired and removed."
            } else {
                log.info "${LOG_TAG}: pinned this device to serial ${maskId(id)}."
            }
        }
        return idx
    }

    log.warn "${LOG_TAG}: ${found.size()} ${UNIT_NOUN}s on this account and no serial number set — using the first " +
             "(${unitName(found[0])}). Set the ${UNIT_TITLE} serial number preference to choose deliberately; " +
             "each additional ${UNIT_NOUN} needs its own Hubitat device using this driver."
    return 0
}

// ---------------------------------------------------------------------------
// Publishing commands
//
// Commands go to the MQTT topic user/{accountId}/device/desired. Since 0.5.1 the
// driver publishes there directly, as the Rheem app and pyeconet (Home Assistant)
// do: TLS on port 1884, the session token as user name, the system key as
// password. By late November 2026 Rheem was answering the REST bridge
// (POST /message/{systemKey}/publish), which earlier versions used, with
// 403 Forbidden for every command, while MQTT kept working.
//
// The REST bridge stays as the fallback when MQTT can't connect. It is also how
// an expired session is noticed: it answers 401, the driver logs in again and
// sends the command once more over MQTT with the new token.
//
// One connection per device. With live updates on, commands use that connection.
// Otherwise one is opened on the first command, reused for commands close
// together, and closed after MQTT_IDLE_SECONDS, with nothing subscribed.
// ---------------------------------------------------------------------------
// Returns true only when the command was accepted, so callers update attributes only
// for commands that actually went out.
//
// target names what the command is for: this device's unit, unless another is given.
boolean publishCommand(Map fields, boolean isRetry = false, Map target = null) {
    if (!state.userToken) {
        log.error "${LOG_TAG}: not logged in — command not sent: ${fields}"
        return false
    }
    if (!state.deviceId || !state.serialNumber || !state.accountId) {
        log.error "${LOG_TAG}: no unit selected — command not sent: ${fields}. Run refresh(), or check the serial number preference."
        return false
    }

    // Millisecond resolution, so commands sent within the same second get distinct IDs
    def stamp = new Date().format("yyyy-MM-dd'T'HH:mm:ss.SSS")
    def mqttPayload = [transactionId: "HUBITAT_${stamp}"] +
        (target ?: [device_name: state.deviceId, serial_number: state.serialNumber]) + fields
    String topic   = "user/${state.accountId}/device/desired"
    String payload = JsonOutput.toJson(mqttPayload)

    String mqttError = mqttPublish(topic, payload)
    if (mqttError == null) return commandSent(fields)
    logDebug "MQTT publish failed (${mqttError}) — trying the REST bridge"

    // Fallback: the ClearBlade REST bridge. The "body" field is the MQTT payload
    // serialized to a string (double-encoded JSON).
    def params = [
        uri        : "${REST_BASE}/message/${SYSTEM_KEY}/publish",
        headers    : authedHeaders(),
        body       : JsonOutput.toJson([topic: topic, body: payload, qos: 0]),
        textParser : true,   // accept any response body without JSON parsing
        timeout    : 15,
    ]

    boolean ok        = false
    boolean expired   = false
    String  restError = null
    try {
        httpPost(params) { resp ->
            if (resp.status == 200)      ok = true
            else if (resp.status == 401) expired = true
            else restError = "HTTP ${resp.status}"
        }
    } catch (Exception e) {
        if (httpErrorStatus(e) == 401) expired = true
        else restError = e.message
    }

    if (expired) {
        handleUnauthorized("command")
        // login() is synchronous, so if it worked a new token is already in place: send once more
        if (!isRetry && state.userToken) return publishCommand(fields, true, target)
        log.error "${LOG_TAG}: command not sent: ${fields}"
        return false
    }
    if (ok) return commandSent(fields)
    log.error "${LOG_TAG}: command not sent: ${fields}. EcoNet's MQTT connection failed (${mqttError}), " +
              "and the fallback was refused (${restError})."
    return false
}

boolean commandSent(Map fields) {
    logDebug "Command published OK: ${fields}"
    if (!fields.keySet().any { it in ACTION_FIELDS }) expectCommand(fields)
    // Re-poll after 5 s to confirm the device accepted the change
    runIn(5, "fetchEquipment")
    return true
}

/** Publish over MQTT, connecting first if needed. Returns null on success, else the reason. */
String mqttPublish(String topic, String payload) {
    String token = state.userToken as String
    // With live updates on, commands share that connection: one per device, and it
    // stays open. liveConnect() subscribes as well, and on failure schedules its retry.
    if (settings.liveUpdates) {
        if (!liveIsConnected() || state.liveToken != token) {
            liveConnect()
            if (!liveIsConnected()) return "live connection unavailable"
            unschedule("liveConnect")   // a pending retry would only drop this connection
        }
        try {
            interfaces.mqtt.publish(topic, payload, 0, false)
            return null
        } catch (Exception e) {
            liveFailed(e.message ?: e.class.simpleName)
            return e.message ?: e.class.simpleName
        }
    }
    try {
        // A new session token means a new connection: the old one logged in with the old token
        if (!liveIsConnected() || state.mqttTokenHash != token.hashCode()) {
            if (liveIsConnected()) interfaces.mqtt.disconnect()
            interfaces.mqtt.connect(MQTT_BROKER, "hubitat_${device.id}_${now()}".toString(), token, SYSTEM_KEY)
            state.mqttTokenHash = token.hashCode()
        }
        interfaces.mqtt.publish(topic, payload, 0, false)
        runIn(MQTT_IDLE_SECONDS, "mqttIdleDisconnect")
        return null
    } catch (Exception e) {
        mqttIdleDisconnect()
        return e.message ?: e.class.simpleName
    }
}

/** Close a command-only connection once it's been idle. A live-updates connection stays. */
void mqttIdleDisconnect() {
    state.remove("mqttTokenHash")
    if (settings.liveUpdates) return
    try {
        if (liveIsConnected()) interfaces.mqtt.disconnect()
    } catch (Exception e) {
        logDebug "MQTT disconnect failed: ${e.message}"
    }
}

// ---------------------------------------------------------------------------
// Scheduling
// ---------------------------------------------------------------------------
void schedulePoll() {
    unschedule("fetchEquipment")
    switch (settings.pollInterval) {
        case "1 minute":   runEvery1Minute("fetchEquipment");    break
        case "5 minutes":  runEvery5Minutes("fetchEquipment");   break
        case "10 minutes": schedule("0 */10 * ? * *", "fetchEquipment"); break
        case "15 minutes": runEvery15Minutes("fetchEquipment");  break
        case "30 minutes": runEvery30Minutes("fetchEquipment");  break
        case "1 hour":     runEvery1Hour("fetchEquipment");      break
        default:           runEvery5Minutes("fetchEquipment")
    }
    logDebug "Poll scheduled: ${settings.pollInterval}"
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------
def baseHeaders() {
    return [
        "ClearBlade-SystemKey"   : SYSTEM_KEY,
        "ClearBlade-SystemSecret": SYSTEM_SECRET,
        "Content-Type"           : "application/json; charset=UTF-8",
    ]
}

def authedHeaders() {
    def h = baseHeaders()
    h["ClearBlade-UserToken"] = state.userToken
    return h
}

String tempUnitLabel() {
    return "°${settings.tempUnit ?: 'F'}"
}

def toDisplayTemp(Number fahrenheit) {
    if (settings.tempUnit == "C") {
        return (((fahrenheit - 32) * 5 / 9) as BigDecimal).setScale(1, BigDecimal.ROUND_HALF_UP)
    }
    return fahrenheit as BigDecimal
}

/**
 * A requested setpoint to whole °F, rounded toward the change it asks for. A dashboard
 * thermostat tile steps by 0.5° unless its increment is changed, so one press of minus
 * from 121 asks for 120.5, which plain rounding would put straight back at 121 (a heat
 * pump water heater owner, 2026-11-30). Within half a degree of the current setpoint
 * plain rounding stays, so a °C value that only shows the setpoint rounded (21.1 for
 * 70 °F) doesn't move it.
 */
def setpointToFahrenheit(Number temp, def current) {
    BigDecimal f = ((settings.tempUnit == "C") ? ((temp * 9 / 5) + 32) : temp) as BigDecimal
    if (current != null) {
        BigDecimal change = f - toFahrenheit(current as BigDecimal)
        if (change >= 0.5) return f.setScale(0, BigDecimal.ROUND_CEILING)
        if (change <= -0.5) return f.setScale(0, BigDecimal.ROUND_FLOOR)
    }
    return f.setScale(0, BigDecimal.ROUND_HALF_UP)
}

/** To whole °F, as the API takes it. Rounded, not truncated: 70.5 is 71, not 70. */
def toFahrenheit(Number temp) {
    def f = (settings.tempUnit == "C") ? ((temp * 9 / 5) + 32) : temp
    return (f as BigDecimal).setScale(0, BigDecimal.ROUND_HALF_UP)
}

/**
 * Identifiers in logs show only their last four characters. Logs get pasted into
 * public forum threads when people ask for help; four characters are still enough
 * to tell units apart.
 */
String maskId(def id) {
    def s = id?.toString()
    if (!s) return "(none)"
    return s.length() <= 4 ? "…${s}" : "…${s.substring(s.length() - 4)}"
}

String maskEmail(def email) {
    def s = email?.toString()
    if (!s) return "(none)"
    int at = s.indexOf("@")
    return at > 0 ? "${s[0]}…${s.substring(at)}" : "…"
}

// ---------------------------------------------------------------------------
// Command values
//
// Commands arrive from the device page, dashboards, Rule Machine, webCoRE and Maker
// API, and the value can come in any shape: numbers as text (Maker API sends nothing
// else), other capitalisation, stray spaces, nothing at all, or a value added to a
// command that takes none (a Rule Machine custom action, community post #58). A value
// the driver can't read is refused with an error naming it; it never falls back to
// some default action.
// ---------------------------------------------------------------------------
/** A command's choice as lower-case text with spaces tidied, or null if none was given. */
String choiceText(def value) {
    def s = value?.toString()?.trim()?.replaceAll(/\s+/, " ")?.toLowerCase()
    return s ?: null
}

/** A command's number, or null after logging why the value can't be used. */
BigDecimal numberArg(def value, String what) {
    def s = value?.toString()?.trim()
    if (s && s.isNumber()) return s as BigDecimal
    log.error "${LOG_TAG}: ${what} needs a number, but got '${value}'"
    return null
}

// Away mode belongs to the location in EcoNet ("I'm Home" / "I'm Away"), and Rheem then
// passes it on to the equipment there. The app sends @AWAY with the location's id and no
// unit (captured from the Android app, 2026-12-31). Until 1.0 the driver sent it with the
// unit's id, as pyeconet does: Rheem accepted that, and nothing changed.
boolean publishAway(boolean away) {
    return publishCommand(["@AWAY": away], false, state.locationId ? [location_id: state.locationId] : null)
}

/** true for away, false for home, or null after logging that the value means neither. */
Boolean awayArg(def value) {
    def s = choiceText(value)
    if (s in ["away", "true", "1", "yes"]) return true
    if (s in ["home", "false", "0", "no"])  return false
    log.error "${LOG_TAG}: away mode '${value}' not recognised; use away or home"
    return null
}

void logsOff() {
    log.info "${LOG_TAG}: debug logging disabled after 30 minutes"
    device.updateSetting("logEnable", [value: "false", type: "bool"])
}

void logDebug(String msg) {
    if (settings.logEnable) log.debug "${LOG_TAG}: ${msg}"
}

// ===== END SHARED CODE =====
