/*
 * Netatmo Weather Wind Gauge - Hubitat Driver
 * Version: 0.6.4
 *
 * Copyright 2026 Brent Rossow
 * SPDX-License-Identifier: Apache-2.0
 *
 * Driver for normalized data supplied by the Netatmo Weather Station parent app.
 */

metadata {
    definition(
        name: "Netatmo Weather Wind Gauge",
        namespace: "brossow",
        author: "Brent Rossow",
        description: "Netatmo Weather Station wind gauge",
        importUrl: "https://raw.githubusercontent.com/brossow/hubitat-drivers/main/netatmo-weather-station/NetatmoWeatherWindGauge.groovy"
    ) {
        capability "Sensor"
        capability "Refresh"
        capability "Battery"

        attribute "windStrength", "number"
        attribute "windAngle", "number"
        attribute "windDirection", "string"
        attribute "gustStrength", "number"
        attribute "gustAngle", "number"
        attribute "gustDirection", "string"
        attribute "maxWindStrength", "number"
        attribute "maxWindAngle", "number"
        attribute "maxWindDirection", "string"
        attribute "dateMaxWindStrength", "string"
        attribute "rfStatus", "number"
        attribute "batteryVp", "number"
        attribute "reachable", "string"
        attribute "healthStatus", "enum", ["online", "offline"]
        attribute "lastSeen", "string"
        attribute "lastMessage", "string"
        attribute "measurementTime", "string"
        attribute "firmware", "number"
        attribute "dataTypes", "string"
        attribute "stationName", "string"
        attribute "moduleName", "string"
        attribute "lastUpdated", "string"
        attribute "driverVersion", "string"
    }
}

private String driverVersion() { return "0.6.4" }

def installed() {
    log.info "Netatmo Weather Wind Gauge installed"
}

def updated() {
    log.info "Netatmo Weather Wind Gauge updated"
}

def refresh() {
    try {
        if (parent) {
            parent.refreshChild(device.deviceNetworkId)
        } else {
            log.warn "Netatmo Weather Wind Gauge refresh skipped: parent app is unavailable"
        }
    } catch (Exception e) {
        log.warn "Netatmo Weather Wind Gauge refresh failed: ${e?.message ?: e}"
    }
}

def updatedFromParent(Map data) {
    if (!(data instanceof Map)) {
        log.warn "Netatmo Weather Wind Gauge update skipped: parent data was missing or invalid"
        return
    }

    Map dashboard = data.dashboard instanceof Map ? (Map)data.dashboard : [:]
    Map metadata = data.metadata instanceof Map ? (Map)data.metadata : [:]
    Map units = data.units instanceof Map ? (Map)data.units : [:]

    sendEventIfPresent("windStrength", dashboard.windStrength, units.wind ?: "km/h")
    sendEventIfPresent("windAngle", dashboard.windAngle, "degrees")
    sendEventIfPresent("windDirection", dashboard.windDirection)
    sendEventIfPresent("gustStrength", dashboard.gustStrength, units.wind ?: "km/h")
    sendEventIfPresent("gustAngle", dashboard.gustAngle, "degrees")
    sendEventIfPresent("gustDirection", dashboard.gustDirection)
    sendEventIfPresent("maxWindStrength", dashboard.maxWindStrength, units.wind ?: "km/h")
    sendEventIfPresent("maxWindAngle", dashboard.maxWindAngle, "degrees")
    sendEventIfPresent("maxWindDirection", dashboard.maxWindDirection)
    sendEventIfPresent("dateMaxWindStrength", dashboard.dateMaxWindStrength)
    sendEventIfPresent("battery", metadata.batteryPercent, "%")
    sendEventIfPresent("rfStatus", metadata.rfStatus)
    sendEventIfPresent("batteryVp", metadata.batteryVp)
    sendEventIfPresent("firmware", metadata.firmware)
    sendEventIfPresent("dataTypes", joinListValue(metadata.dataTypes))
    sendEventIfPresent("reachable", data.reachable == null ? null : data.reachable.toString())
    // Hubitat's device-health convention: online while Netatmo reports the device reachable
    sendEventIfPresent("healthStatus", data.reachable == null ? null : (data.reachable ? "online" : "offline"))
    sendEventIfPresent("stationName", data.stationName)
    sendEventIfPresent("moduleName", data.moduleName)

    String lastSeenValue = formatEpochSeconds(data.lastSeen)
    sendEventIfPresent("lastSeen", lastSeenValue)
    String lastMessageValue = formatEpochSeconds(data.lastMessage)
    sendEventIfPresent("lastMessage", lastMessageValue)
    sendEventIfPresent("measurementTime", data.measurementTime)
    sendEvent(name: "lastUpdated", value: formatNow())
    sendEvent(name: "driverVersion", value: driverVersion())
}

private void sendEventIfPresent(String name, Object value, String unit = null) {
    if (value == null) {
        return
    }

    Map event = [name: name, value: value]
    if (unit) {
        event.unit = unit
    }
    sendEvent(event)
}

private String joinListValue(Object value) {
    if (value == null) {
        return null
    }
    if (value instanceof List) {
        return value.collect { it as String }.join(", ")
    }
    return value as String
}

private String formatEpochSeconds(Object value) {
    Long seconds = safeLong(value)
    if (seconds == null) {
        return null
    }

    try {
        return new Date(seconds * 1000L).format("yyyy-MM-dd HH:mm:ss z", location?.timeZone ?: TimeZone.getDefault())
    } catch (Exception e) {
        log.warn "Could not format Netatmo lastSeen value ${value}: ${e?.message ?: e}"
        return value as String
    }
}

private String formatNow() {
    return new Date().format("yyyy-MM-dd HH:mm:ss z", location?.timeZone ?: TimeZone.getDefault())
}

private Long safeLong(Object value) {
    try {
        return value == null ? null : value as Long
    } catch (Exception e) {
        log.warn "Could not convert Netatmo value to Long: ${value}"
        return null
    }
}
