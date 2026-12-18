/*
 * Netatmo Weather Indoor Module - Hubitat Driver
 * Version: 0.6.5
 *
 * Copyright 2026 Brent Rossow
 * SPDX-License-Identifier: Apache-2.0
 *
 * Driver for normalized data supplied by the Netatmo Weather Station parent app.
 */

metadata {
    definition(
        name: "Netatmo Weather Indoor Module",
        namespace: "brossow",
        author: "Brent Rossow",
        description: "Netatmo Weather Station additional indoor module",
        importUrl: "https://raw.githubusercontent.com/brossow/hubitat-drivers/main/netatmo-weather-station/NetatmoWeatherIndoorModule.groovy"
    ) {
        capability "Sensor"
        capability "Refresh"
        capability "Battery"
        capability "TemperatureMeasurement"
        capability "RelativeHumidityMeasurement"
        capability "CarbonDioxideMeasurement"

        attribute "minTemperature", "number"
        attribute "maxTemperature", "number"
        attribute "minTemperatureTime", "string"
        attribute "maxTemperatureTime", "string"
        attribute "rfStatus", "number"
        attribute "batteryVp", "number"
        attribute "reachable", "string"
        attribute "lastSeen", "string"
        attribute "lastMessage", "string"
        attribute "measurementTime", "string"
        attribute "temperatureTrend", "string"
        attribute "healthIndex", "number"
        attribute "healthStatus", "enum", ["online", "offline"]
        attribute "firmware", "number"
        attribute "dataTypes", "string"
        attribute "stationName", "string"
        attribute "moduleName", "string"
        attribute "lastUpdated", "string"
        attribute "driverVersion", "string"
    }
}

private String driverVersion() { return "0.6.5" }

def installed() {
    log.info "Netatmo Weather Indoor Module installed"
}

def updated() {
    log.info "Netatmo Weather Indoor Module updated"
}

def refresh() {
    try {
        if (parent) {
            parent.refreshChild(device.deviceNetworkId)
        } else {
            log.warn "Netatmo Weather Indoor Module refresh skipped: parent app is unavailable"
        }
    } catch (Exception e) {
        log.warn "Netatmo Weather Indoor Module refresh failed: ${e?.message ?: e}"
    }
}

def updatedFromParent(Map data) {
    if (!(data instanceof Map)) {
        log.warn "Netatmo Weather Indoor Module update skipped: parent data was missing or invalid"
        return
    }

    Map dashboard = data.dashboard instanceof Map ? (Map)data.dashboard : [:]
    Map metadata = data.metadata instanceof Map ? (Map)data.metadata : [:]
    Map units = data.units instanceof Map ? (Map)data.units : [:]

    sendEventIfPresent("temperature", dashboard.temperature, units.temperature ?: temperatureUnit())
    sendEventIfPresent("minTemperature", dashboard.minTemperature, units.temperature ?: temperatureUnit())
    sendEventIfPresent("maxTemperature", dashboard.maxTemperature, units.temperature ?: temperatureUnit())
    sendEventIfPresent("minTemperatureTime", dashboard.minTemperatureTime)
    sendEventIfPresent("maxTemperatureTime", dashboard.maxTemperatureTime)
    sendEventIfPresent("humidity", dashboard.humidity, "%")
    sendEventIfPresent("carbonDioxide", dashboard.co2, "ppm")
    sendEventIfPresent("battery", metadata.batteryPercent, "%")
    sendEventIfPresent("rfStatus", metadata.rfStatus)
    sendEventIfPresent("batteryVp", metadata.batteryVp)
    sendEventIfPresent("firmware", metadata.firmware)
    sendEventIfPresent("dataTypes", joinListValue(metadata.dataTypes))
    sendEventIfPresent("temperatureTrend", dashboard.tempTrend)
    sendEventIfPresent("healthIndex", dashboard.healthIndex)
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

private String temperatureUnit() {
    return location?.temperatureScale ?: "F"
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
