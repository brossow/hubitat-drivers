/*
 * Netatmo Weather Station - Hubitat App
 * Version: 0.6.6
 *
 * Copyright 2026 Brent Rossow
 * SPDX-License-Identifier: Apache-2.0
 *
 * Connects Netatmo Weather Station devices to Hubitat.
 *
 * The parent app owns OAuth, Netatmo API calls, discovery, normalization,
 * child creation, manual refresh, and scheduled polling. Child drivers only
 * consume normalized data from this app.
 */

import groovy.transform.Field

// Netatmo tokens are shared by every execution of this app through an in-memory copy,
// and saved with atomicState so they reach the database at once. Plain state is a
// per-execution copy saved when the execution ends, so two overlapping executions
// could each renew with the same one-time refresh token, or an older execution could
// save stale tokens back after a newer one renewed them. Either way Netatmo would
// reject the next renewal and sign the hub out.
@Field static final java.util.concurrent.ConcurrentHashMap tokenCache = new java.util.concurrent.ConcurrentHashMap()
// Only one execution renews at a time; the rest wait and then use what it got.
@Field static final java.util.concurrent.Semaphore tokenLock = new java.util.concurrent.Semaphore(1)
@Field static long tokenLockTakenAt = 0L
// The latest station data, so a rule refreshing several devices makes one Netatmo call
// rather than one per device. getstationsdata returns every module at once.
@Field static final java.util.concurrent.ConcurrentHashMap stationCache = new java.util.concurrent.ConcurrentHashMap()

definition(
    name: "Netatmo Weather Station",
    namespace: "brossow",
    author: "Brent Rossow",
    description: "Connect Netatmo Weather Stations to Hubitat",
    category: "Weather",
    iconUrl: "https://s3.amazonaws.com/smartapp-icons/Partner/netamo-icon-1.png",
    iconX2Url: "https://s3.amazonaws.com/smartapp-icons/Partner/netamo-icon-1%402x.png",
    oauth: true,
    singleInstance: true,
    menu: "Integrations",
    importUrl: "https://raw.githubusercontent.com/brossow/hubitat-drivers/main/netatmo-weather-station/NetatmoWeatherStationConnect.groovy"
)

preferences {
    page(name: "mainPage", title: "Netatmo Weather Station", install: true, uninstall: true)
}

mappings {
    path("/oauth/callback") { action: [GET: "oauthCallback"] }
    path("/webhook") { action: [POST: "webhookEvent"] }
}

private String appVersion() { return "0.6.6" }
private String netatmoApiBaseUrl() { return "https://api.netatmo.com" }
private String netatmoAuthorizePath() { return "/oauth2/authorize" }
private String netatmoTokenPath() { return "/oauth2/token" }
private Integer tokenRefreshBufferSeconds() { return 300 }
private String webhooksPath() { return "/webhooks/v1/" }
private Long rateLimitDefaultBackoffMs() { return 15 * 60000L }
private Long rateLimitMaxBackoffMs() { return 60 * 60000L }
private Long childRefreshCacheMs() { return 60000L }
// Netatmo's cloud copy of station data changes about every 10 minutes, so two reads per
// update is plenty however many events arrive.
private Long webhookMinFetchSpacingMs() { return 5 * 60000L }
private Long webhookFirstFetchDelayMs() { return 10000L }
// Scheduled polls stand down only while device events have been arriving this recently.
private Long webhookCoverageWindowMs() { return 30 * 60000L }

def installed() {
    log.info "Netatmo Weather Station installed"
    initialize()
}

def updated() {
    log.info "Netatmo Weather Station settings updated"
    initialize()
}

def uninstalled() {
    unschedule()
    if (atomicState.webhookRegistered == true) {
        try {
            unregisterWebhook()
        } catch (Exception e) {
            log.warn "Could not remove the Netatmo webhook while uninstalling: ${exceptionSummary(e)}"
        }
    }
    log.info "Netatmo Weather Station uninstalled"
}

def initialize() {
    state.setupCompleted = true
    unschedule()
    state.appVersion = appVersion()
    migrateNetatmoTokenState()
    ensureEndpointAccessToken()
    stationCache.remove(app.id)   // unit preferences may have changed
    migrateRemovedPollInterval()
    schedulePolling()
    if (settings.useWebhooks == true || atomicState.webhookRegistered == true) {
        runIn(3, "syncWebhookRegistration")
    }
}

def mainPage() {
    migrateNetatmoTokenState()
    Boolean endpointOauthReady = ensureEndpointAccessToken()
    String authorizationUrl = endpointOauthReady && credentialsConfigured() ? buildAuthorizeUrl() : ""
    migrateRemovedPollInterval()
    repairStalePollingIfNeeded()

    return dynamicPage(name: "mainPage", title: "Netatmo Weather Station", install: true, uninstall: true) {
        if (!setupSaved()) {
            section {
                paragraph urgentCalloutHtml("<b>This integration is not added to your hub yet.</b> " +
                    "Nothing on this page is saved, and polling will not start, until you scroll to the bottom of this page " +
                    "and click <b>Done</b> in the lower right. You can come back and change any of these settings afterward.")
            }
        }

        section("Netatmo API Credentials") {
            paragraph "Create an application at https://dev.netatmo.com/ and enter its client credentials here."
            input name: "clientId",
                type: "text",
                title: "Client ID",
                required: true,
                submitOnChange: true
            input name: "clientSecret",
                type: "password",
                title: "Client Secret",
                required: true,
                submitOnChange: true
        }

        section("Authorization") {
            paragraph authenticationStatusText()
            if (!endpointOauthReady) {
                paragraph "Hubitat app OAuth is not enabled yet. Go to Apps code, open Netatmo Weather Station, click OAuth, enable it, then return here."
            } else if (credentialsConfigured()) {
                paragraph authorizationLinkHtml(authorizationUrl, state.netatmoAuthenticated ? "Reauthorize Netatmo" : "Authorize Netatmo")
                if (state.netatmoAuthenticated) {
                    input name: "clearAuthorization",
                        type: "button",
                        title: "Clear stored Netatmo tokens"
                    paragraph "Clearing tokens signs this hub out of Netatmo and hides the sections below until you authorize again. It does not delete child devices, and it does not change anything in your Netatmo account."
                }
            } else {
                paragraph "Enter your Netatmo Client ID and Client Secret above. After typing the secret, click elsewhere on the page or press Enter so Hubitat registers it, and the authorization link will appear here."
            }
        }

        if (state.netatmoAuthenticated) {
            section("Diagnostics") {
                input name: "testStationsData",
                    type: "button",
                    title: "Test Netatmo connection"
                input name: "inspectAvailableFields",
                    type: "button",
                    title: "Inspect available fields"
                if (state.lastFieldDiagnostic) {
                    input name: "clearFieldDiagnostic",
                        type: "button",
                        title: "Clear field diagnostics"
                }
                paragraph diagnosticStatusText()
                if (state.lastFieldDiagnostic) {
                    paragraph fieldDiagnosticDisplayHtml(state.lastFieldDiagnostic instanceof Map ? (Map)state.lastFieldDiagnostic : [:])
                }
            }

            Map discovery = cachedDiscovery()
            List selectedDnis = selectedDeviceDniList()

            section("Discovery") {
                if (discovery) {
                    input name: "selectedDeviceDnis",
                        type: "enum",
                        title: "Select Netatmo devices",
                        description: "Tap to choose which discovered devices Hubitat should create.",
                        options: discoverySelectionOptions(discovery),
                        multiple: true,
                        required: false,
                        submitOnChange: true
                    paragraph selectionSummaryHtml(discovery, selectedDnis)
                    paragraph discoveryDisplayHtml(discovery)
                } else {
                    paragraph calloutHtml("No devices have been discovered yet. Click <b>Refresh station discovery</b> below to look for your Netatmo stations and modules.")
                }
                input name: "refreshDiscovery",
                    type: "button",
                    title: "Refresh station discovery"
                paragraph discoveryStatusText()
            }

            if (selectedDnis) {
                section("Child Devices") {
                    paragraph "Supported child devices: Base Station, Outdoor Module, Indoor Module, Rain Gauge, and Wind Gauge."
                    if (hasChildDevices()) {
                        input name: "syncLabels",
                            type: "bool",
                            title: "Sync child labels from Netatmo names",
                            description: "Renames existing child devices to match their current Netatmo names the next time you create/update devices.",
                            defaultValue: false,
                            required: false
                    }
                    paragraph childDeviceStatusHtml(selectedDnis)
                    input name: "syncSupportedDevices",
                        type: "button",
                        title: "Create/update selected supported devices"
                    paragraph supportedDeviceSyncStatusText()
                }
            }

            section("Units") {
                input name: "temperatureUnitPreference",
                    type: "enum",
                    title: "Temperature",
                    options: [
                        "location": "Hubitat location default",
                        "C": "Celsius",
                        "F": "Fahrenheit"
                    ],
                    defaultValue: "location",
                    required: true
                input name: "pressureUnitPreference",
                    type: "enum",
                    title: "Pressure",
                    options: [
                        "hpa": "hPa / mbar",
                        "inHg": "inHg"
                    ],
                    defaultValue: "hpa",
                    required: true
                input name: "rainUnitPreference",
                    type: "enum",
                    title: "Rain",
                    options: [
                        "mm": "mm",
                        "in": "inches"
                    ],
                    defaultValue: "mm",
                    required: true
                input name: "windUnitPreference",
                    type: "enum",
                    title: "Wind speed",
                    options: [
                        "kmh": "km/h",
                        "mph": "mph",
                        "ms": "m/s",
                        "kn": "knots"
                    ],
                    defaultValue: defaultWindUnitPreference(),
                    required: true
                input name: "windDirectionDisplayPreference",
                    type: "enum",
                    title: "Wind direction",
                    options: [
                        "angle": "Numeric angle",
                        "cardinal": "Text direction",
                        "both": "Angle and text direction"
                    ],
                    defaultValue: "both",
                    required: true
                paragraph "Unit preferences are applied by the parent app before child devices are updated."
            }

            section("Polling") {
                input name: "pollIntervalMinutes",
                    type: "enum",
                    title: "Poll Interval",
                    options: pollIntervalOptions(),
                    defaultValue: "5",
                    required: true
                input name: "runPollNow",
                    type: "button",
                    title: "Run poll now"
                input name: "reschedulePolling",
                    type: "button",
                    title: "Reschedule polling"
                paragraph "Netatmo updates its copy of your station's readings about every 10 minutes, so polling more often than that doesn't get newer values."
                String healthWarning = pollHealthWarningText()
                if (healthWarning) {
                    paragraph healthWarning
                }
                paragraph pollStatusText()
            }

            section("Webhooks (beta)") {
                paragraph "Netatmo can tell the hub when your station has something new, instead of the hub asking on a schedule. Scheduled polling stays set up as the fallback, and stands down while webhooks are arriving."
                input name: "useWebhooks",
                    type: "bool",
                    title: "Receive webhooks from Netatmo",
                    defaultValue: false,
                    required: false
                paragraph webhookStatusText()
                String replaceText = webhookReplaceText()
                if (replaceText) {
                    paragraph replaceText
                    input name: "replaceWebhook",
                        type: "button",
                        title: "Replace it with this hub's address"
                }
                String samples = webhookSamplesHtml()
                if (samples) {
                    paragraph samples
                }
            }
        }

        section("Logging") {
            input name: "debugLogging",
                type: "bool",
                title: "Enable debug logging",
                defaultValue: false,
                required: false
        }

        section {
            paragraph setupSaved()
                ? "Changes on this page take effect when you click <b>Done</b> below."
                : urgentCalloutHtml("<b>Don't forget:</b> click <b>Done</b> in the lower right to finish adding this integration.")
            paragraph versionText()
        }
    }
}

private Boolean hasChildDevices() {
    return !!(getChildDevices() ?: [])
}

private String calloutHtml(String message) {
    return "<div style=\"padding:10px 12px;border-left:4px solid #f0ad4e;background:#fdf7ec;color:#202124;\">${message}</div>"
}

private String successCalloutHtml(String message) {
    return "<div style=\"padding:10px 12px;border-left:4px solid #5cb85c;background:#f1f8f1;color:#202124;\">${message}</div>"
}

private String urgentCalloutHtml(String message) {
    return "<div style=\"padding:12px 14px;border-left:5px solid #d9534f;background:#fdf0ef;color:#202124;font-size:1.05em;\">${message}</div>"
}

// True once Hubitat has actually installed this app instance, which only happens
// when Done is clicked. Installs predating this flag have already polled.
private Boolean setupSaved() {
    if (state.setupCompleted) {
        return true
    }

    if (state.lastPollAt) {
        state.setupCompleted = true
        return true
    }

    return false
}

private String childDeviceStatusHtml(List selectedDnis) {
    List missing = selectedDnis.findAll { !getChildDevice(it as String) }

    if (!missing) {
        return successCalloutHtml("All ${selectedDnis.size()} selected device(s) exist in Hubitat.")
    }

    return calloutHtml("<b>${missing.size()} of ${selectedDnis.size()} selected device(s) have not been created in Hubitat yet.</b> " +
        "Click <b>Create/update selected supported devices</b> below.")
}

private String selectionSummaryHtml(Map discovery, List selectedDnis) {
    if (!selectedDnis) {
        return calloutHtml("<b>No devices are selected yet.</b> Use <b>Select Netatmo devices</b> above and choose the " +
            "${discovery.size()} discovered device(s) you want in Hubitat. Nothing is created until you select at least one.")
    }

    List names = selectedDnis.collect { dni ->
        Map device = discovery[dni] instanceof Map ? (Map)discovery[dni] : null
        device ? (device.displayName as String) : (dni as String)
    }

    return "<div style=\"padding:10px 12px;border-left:4px solid #5cb85c;background:#f1f8f1;color:#202124;\">" +
        "<b>${selectedDnis.size()} device(s) selected:</b> ${names.join(', ')}</div>"
}

def appButtonHandler(String buttonName) {
    debugLog "Button pressed: ${buttonName}"

    if (buttonName == "testStationsData") {
        runStationsDataDiagnostic()
        return
    }

    if (buttonName == "inspectAvailableFields") {
        runFieldDiagnostic()
        return
    }

    if (buttonName == "clearFieldDiagnostic") {
        clearFieldDiagnostic()
        return
    }

    if (buttonName == "refreshDiscovery") {
        runStationDiscovery()
        return
    }

    if (buttonName == "syncSupportedDevices") {
        syncSelectedSupportedDevices()
        return
    }

    if (buttonName == "runPollNow") {
        pollSafely()
        return
    }

    if (buttonName == "reschedulePolling") {
        reschedulePolling("Manual reschedule requested from the app page.")
        return
    }

    if (buttonName == "replaceWebhook") {
        replaceBlockingWebhooks()
        return
    }

    if (buttonName == "clearAuthorization") {
        if (atomicState.webhookRegistered == true) {
            unregisterWebhook()
        }
        clearAuthState()
        state.lastDiagnosticStatus = "Authorization cleared."
        state.lastDiscoveryStatus = "Authorization cleared. Discovery cache was not refreshed."
        log.info "Netatmo authorization state cleared"
        return
    }

    log.warn "Unhandled button action: ${buttonName}"
}

String authenticationStatusText() {
    if (state.netatmoAuthenticated && isTokenValid()) {
        return "Authenticated. Access token appears valid until ${formatTimestamp(netatmoTokenExpiresAt())}."
    }

    if (state.netatmoAuthenticated && netatmoRefreshToken()) {
        return "Authenticated, but the access token is expired or near expiry. It will be refreshed before the next API call."
    }

    return "Not authenticated."
}

String diagnosticStatusText() {
    return state.lastDiagnosticStatus ?: "No diagnostic has been run yet."
}

String discoveryStatusText() {
    if (state.lastDiscoveryStatus) {
        String timestamp = state.lastDiscoveryAt ? " Last refreshed ${formatTimestamp(state.lastDiscoveryAt)}." : ""
        return "${state.lastDiscoveryStatus}${timestamp}"
    }

    return "No discovery has been run yet."
}

String supportedDeviceSyncStatusText() {
    if (state.lastSupportedDeviceSyncStatus) {
        String timestamp = state.lastSupportedDeviceSyncAt ? " on ${formatTimestamp(state.lastSupportedDeviceSyncAt)}" : ""
        return "Most recent sync${timestamp}: ${state.lastSupportedDeviceSyncStatus}"
    }

    if (state.lastBaseStationSyncStatus) {
        String timestamp = state.lastBaseStationSyncAt ? " on ${formatTimestamp(state.lastBaseStationSyncAt)}" : ""
        return "Most recent sync${timestamp}: ${state.lastBaseStationSyncStatus}"
    }

    return "No supported child device sync has been run yet."
}

String pollStatusText() {
    String interval = pollIntervalSetting()
    String configured = interval == "Disabled" ? "Polling is disabled." : "Polling every ${interval} minute(s)."
    if (state.lastPollStatus) {
        String timestamp = state.lastPollAt ? " Last poll ${formatTimestamp(state.lastPollAt)}." : ""
        String scheduled = !state.lastPollAt && state.pollScheduledAt ? " Scheduled ${formatTimestamp(state.pollScheduledAt)}." : ""
        String rescheduled = state.pollRescheduledAt ? " Last rescheduled ${formatTimestamp(state.pollRescheduledAt)}." : ""
        String message = state.lastPollMessage ? " ${state.lastPollMessage}" : ""
        return "${configured} Last status: ${state.lastPollStatus}.${message}${timestamp}${scheduled}${rescheduled}"
    }

    return interval == "Disabled" ? configured : "${configured} Waiting for Hubitat to schedule the first poll. Click Done after changing the interval."
}

String pollHealthWarningText() {
    if (pollingDisabled() || state.netatmoAuthenticated != true || !selectedDeviceDniList()) {
        return ""
    }

    Long staleSince = pollingStaleSince()
    if (!staleSince) {
        return ""
    }

    return "Warning: scheduled polling appears stale. Last expected activity was ${formatTimestamp(staleSince)}. Click Run poll now to test the data path, or Reschedule polling to refresh the Hubitat schedule."
}

// 1-minute polling was removed in 0.6.3. Netatmo only updates readings about every 10
// minutes, and from 1 March 2027 it allows 100 API calls per user per hour.
private String pollIntervalSetting() {
    String interval = settings.pollIntervalMinutes ?: "5"
    return interval == "1" ? "5" : interval
}

private Boolean migrateRemovedPollInterval() {
    if ((settings.pollIntervalMinutes as String) != "1") {
        return false
    }
    app.updateSetting("pollIntervalMinutes", [type: "enum", value: "5"])
    log.info "Netatmo poll interval changed from 1 minute to 5 minutes: the 1-minute option has been removed, because Netatmo only updates readings about every 10 minutes"
    return true
}

Map pollIntervalOptions() {
    return [
        "Disabled": "Disabled",
        "5": "5 minutes",
        "10": "10 minutes",
        "15": "15 minutes",
        "30": "30 minutes"
    ]
}

Boolean credentialsConfigured() {
    return !!(settings.clientId?.trim() && settings.clientSecret?.trim())
}

String buildAuthorizeUrl() {
    if (!credentialsConfigured()) {
        return ""
    }

    state.netatmoOAuthState = UUID.randomUUID().toString()

    Map query = [
        response_type: "code",
        client_id: settings.clientId?.trim(),
        redirect_uri: callbackUrl(),
        scope: "read_station",
        state: state.netatmoOAuthState
    ]

    String url = "${netatmoApiBaseUrl()}${netatmoAuthorizePath()}?${toQueryString(query)}"
    debugLog "Generated Netatmo authorization URL"
    return url
}

String authorizationLinkHtml(String authorizationUrl, String label) {
    return "<a href=\"${escapeHtml(authorizationUrl)}\" target=\"_blank\" rel=\"noopener noreferrer\">${escapeHtml(label)}</a>"
}

def oauthCallback() {
    debugLog "OAuth callback received with params: ${safeCallbackParams(params)}"

    if (params.error) {
        log.error "Netatmo authorization failed: ${params.error} ${params.error_description ?: ''}"
        state.netatmoAuthenticated = false
        return renderCallbackPage(
            "Netatmo authorization failed",
            "Netatmo returned: ${params.error}",
            callbackRemediationText(params.error as String))
    }

    if (!params.code) {
        log.error "Netatmo authorization callback did not include an authorization code"
        state.netatmoAuthenticated = false
        return renderCallbackPage("Netatmo authorization failed", "No authorization code was returned.")
    }

    if (!params.state || params.state != state.netatmoOAuthState) {
        log.error "Netatmo authorization state mismatch"
        state.netatmoAuthenticated = false
        return renderCallbackPage("Netatmo authorization failed", "The authorization state did not match. Please try again.")
    }

    if (exchangeCodeForTokens(params.code as String)) {
        state.netatmoAuthenticated = true
        state.lastDiagnosticStatus = "Authorization complete. Testing the Netatmo connection..."
        state.lastDiscoveryStatus = "Authorization complete. Looking for your Netatmo devices..."
        runIn(2, "runPostAuthorizationSetup")
        log.info "Netatmo authorization completed successfully"
        return renderCallbackPage(
            "Netatmo authorization succeeded",
            "Authorization is complete. Hubitat is testing the connection and looking for your Netatmo devices now.")
    }

    state.netatmoAuthenticated = false
    return renderCallbackPage("Netatmo authorization failed", "Token exchange failed. Check Hubitat logs for details.")
}

Boolean isTokenValid() {
    Long expiresAt = netatmoTokenExpiresAt()
    if (!netatmoAccessToken() || !expiresAt) {
        return false
    }

    Long refreshAt = expiresAt - (tokenRefreshBufferSeconds() * 1000L)
    return now() < refreshAt
}

Boolean ensureValidToken() {
    if (isTokenValid()) {
        return true
    }
    return renewToken(null)
}

// Renews the access token, one execution at a time. rejectedAccessToken is the token
// Netatmo just refused (401/403), or null when renewing because it is about to expire.
// After waiting for the lock, an execution first checks whether another one already
// renewed, and uses that instead of spending the refresh token a second time.
private Boolean renewToken(String rejectedAccessToken) {
    if (!acquireTokenLock()) {
        log.warn "Netatmo token renewal is already in progress elsewhere; will retry on the next poll"
        return false
    }
    try {
        String current = netatmoAccessToken()
        Boolean alreadyRenewed = rejectedAccessToken == null ? isTokenValid() : (current && current != rejectedAccessToken)
        if (alreadyRenewed) {
            debugLog "Netatmo token was already renewed by another execution"
            return true
        }

        if (!netatmoRefreshToken()) {
            log.error "Netatmo token refresh skipped: no refresh token is stored"
            state.netatmoAuthenticated = false
            return false
        }

        return refreshAccessToken()
    } finally {
        tokenLockTakenAt = 0L
        // Never more than one permit, even after a takeover from an execution that
        // later turns out to have been slow rather than stuck
        if (tokenLock.availablePermits() == 0) {
            tokenLock.release()
        }
    }
}

private Boolean acquireTokenLock() {
    if (tokenLock.tryAcquire(30, java.util.concurrent.TimeUnit.SECONDS)) {
        tokenLockTakenAt = now()
        return true
    }
    // A renewal can't legitimately take minutes (the request times out long before).
    // If the lock has been held that long, the execution holding it was cut off
    // without releasing it, so take it over rather than never renewing again.
    if (tokenLockTakenAt && now() - tokenLockTakenAt > 120000L) {
        log.warn "Netatmo token lock was held for over 2 minutes; taking it over"
        tokenLockTakenAt = now()
        return true
    }
    return false
}

Boolean refreshAccessToken() {
    if (!credentialsConfigured()) {
        log.error "Netatmo token refresh skipped: client credentials are not configured"
        state.netatmoAuthenticated = false
        return false
    }

    Map body = [
        grant_type: "refresh_token",
        refresh_token: netatmoRefreshToken(),
        client_id: settings.clientId?.trim(),
        client_secret: settings.clientSecret?.trim()
    ]

    // Only a definite rejection from Netatmo signs the hub out. A timeout, network
    // error or Netatmo outage leaves the stored tokens alone so the next poll retries;
    // marking the app unauthenticated here used to stop polling until someone
    // reauthorized by hand.
    try {
        Boolean tokensStored = false
        httpPost(tokenRequestParams(body)) { resp ->
            Map tokenData = responseDataAsMap(resp?.data)
            tokensStored = storeTokenData(tokenData)
        }

        if (tokensStored) {
            state.netatmoAuthenticated = true
            debugLog "Netatmo access token refreshed; expires at ${formatTimestamp(netatmoTokenExpiresAt())}"
            return true
        }

        log.warn "Netatmo token refresh returned no usable tokens; will retry on the next poll"
    } catch (Exception e) {
        Integer status = responseStatusFromException(e)
        if (tokenRefreshRejected(status)) {
            log.error "Netatmo rejected the token refresh (${exceptionSummary(e)}). Reauthorize Netatmo from the integration page."
            debugLog "Netatmo token refresh exception details: ${e}"
            state.netatmoAuthenticated = false
            return false
        }

        log.warn "Netatmo token refresh failed temporarily (${exceptionSummary(e)}); will retry on the next poll"
        debugLog "Netatmo token refresh exception details: ${e}"
    }

    return false
}

// 400 and 401 from the token endpoint mean the refresh token or client credentials
// were refused (invalid_grant, invalid_client): only reauthorizing fixes that.
// Anything else, including no response at all, is treated as temporary.
private Boolean tokenRefreshRejected(Integer status) {
    return status == 400 || status == 401
}

Map apiRequest(String method, String path, Map query = [:], Object body = null) {
    return apiRequestInternal(method, path, query, body, true)
}

private Map apiRequestInternal(String method, String path, Map query = [:], Object body = null, Boolean allowRetry) {
    String verb = (method ?: "GET").toUpperCase()

    if (rateLimited()) {
        debugLog "Netatmo API ${verb} ${path} skipped: waiting out the rate limit"
        return [success: false, status: 429, data: null, error: rateLimitText()]
    }

    if (!ensureValidToken()) {
        log.error "Netatmo API request skipped: authentication is not valid"
        return [success: false, status: null, data: null, error: "Authentication is not valid"]
    }

    String accessTokenUsed = netatmoAccessToken()
    Map requestParams = [
        uri: buildApiUrl(path),
        query: query ?: [:],
        headers: ["Authorization": "Bearer ${accessTokenUsed}"],
        contentType: "application/json"
    ]

    if (body != null) {
        requestParams.body = body
        requestParams.requestContentType = "application/json"
    }

    try {
        Map result = [success: false, status: null, data: null, error: null]

        if (verb == "GET") {
            httpGet(requestParams) { resp ->
                result = [success: successStatus(resp?.status), status: resp?.status, data: resp?.data, error: null]
            }
        } else if (verb == "POST") {
            httpPost(requestParams) { resp ->
                result = [success: successStatus(resp?.status), status: resp?.status, data: resp?.data, error: null]
            }
        } else if (verb == "PUT") {
            httpPut(requestParams) { resp ->
                result = [success: successStatus(resp?.status), status: resp?.status, data: resp?.data, error: null]
            }
        } else if (verb == "DELETE") {
            httpDelete(requestParams) { resp ->
                result = [success: successStatus(resp?.status), status: resp?.status, data: resp?.data, error: null]
            }
        } else {
            log.error "Unsupported Netatmo API method: ${verb}"
            return [success: false, status: null, data: null, error: "Unsupported method: ${verb}"]
        }

        if (result.success) {
            debugLog "Netatmo API ${verb} ${path} succeeded with status ${result.status}"
        } else {
            log.warn "Netatmo API ${verb} ${path} returned status ${result.status}"
        }
        return result
    } catch (Exception e) {
        Integer status = responseStatusFromException(e)
        Integer errorCode = netatmoErrorCode(e)

        // "Too many requests" is not a token problem. Renewing and retrying would only
        // spend more of the allowance, so hold off instead.
        if (status == 429 || (status == 403 && errorCode == 26)) {
            startRateLimitBackoff(e)
            return [success: false, status: status, data: null, error: rateLimitText()]
        }

        // Netatmo answers an expired or revoked access token with 403 (error codes 2
        // and 3), not 401, so both refresh the token and retry once.
        if (tokenProblem(status, errorCode) && allowRetry) {
            log.warn "Netatmo API request returned ${status}; refreshing token and retrying once"
            if (renewToken(accessTokenUsed)) {
                return apiRequestInternal(method, path, query, body, false)
            }
            log.error "Netatmo API retry skipped: token refresh after ${status} failed"
            return [success: false, status: status, data: null, error: "Unauthorized and token refresh failed"]
        }

        log.error "Netatmo API ${verb} ${path} failed: ${exceptionSummary(e)}"
        debugLog "Netatmo API exception details: ${e}"
        return [success: false, status: status, data: null, error: exceptionSummary(e)]
    }
}

// A 403 can also mean "forbidden" or "unable to execute", which a new token won't fix.
// A 403 without a readable error code gets the benefit of the doubt: one renewal and retry.
private Boolean tokenProblem(Integer status, Integer errorCode) {
    if (status == 401) {
        return true
    }
    return status == 403 && (errorCode == null || errorCode in [-2, -1, 1, 2, 3])
}

private Integer netatmoErrorCode(Exception e) {
    try {
        Object data = e?.response?.data
        if (data instanceof String) {
            data = parseJson(data as String)
        }
        return data instanceof Map && data.error instanceof Map ? safeInteger(data.error.code) : null
    } catch (Exception ignored) {
        return null
    }
}

private void startRateLimitBackoff(Exception e) {
    Long retryAfter = retryAfterSeconds(e)
    Long backoff = retryAfter ? Math.min(Math.max(retryAfter * 1000L, 60000L), rateLimitMaxBackoffMs()) : rateLimitDefaultBackoffMs()
    atomicState.netatmoRateLimitedUntil = now() + backoff
    log.warn "Netatmo says this account has reached its API limit. ${rateLimitText()}"
}

private Long retryAfterSeconds(Exception e) {
    try {
        Object header = e?.response?.headers?."Retry-After"
        return safeLong(header?.value)
    } catch (Exception ignored) {
        return null
    }
}

private Boolean rateLimited() {
    Long until = safeLong(atomicState.netatmoRateLimitedUntil)
    return until != null && now() < until
}

private String rateLimitText() {
    return "Netatmo's API limit was reached; requests resume after ${formatTimestamp(atomicState.netatmoRateLimitedUntil)}."
}

Boolean exchangeCodeForTokens(String code) {
    if (!credentialsConfigured()) {
        log.error "Netatmo token exchange skipped: client credentials are not configured"
        return false
    }

    Map body = [
        grant_type: "authorization_code",
        client_id: settings.clientId?.trim(),
        client_secret: settings.clientSecret?.trim(),
        code: code,
        redirect_uri: callbackUrl(),
        scope: "read_station"
    ]

    try {
        Boolean tokensStored = false
        httpPost(tokenRequestParams(body)) { resp ->
            Map tokenData = responseDataAsMap(resp?.data)
            tokensStored = storeTokenData(tokenData)
        }

        if (tokensStored) {
            debugLog "Netatmo token exchange succeeded; expires at ${formatTimestamp(netatmoTokenExpiresAt())}"
            return true
        }

        log.error "Netatmo token exchange failed: token response was missing required fields"
    } catch (Exception e) {
        log.error "Netatmo token exchange failed: ${exceptionSummary(e)}"
        debugLog "Netatmo token exchange exception details: ${e}"
    }

    return false
}

void clearAuthState() {
    forgetTokens()
    state.remove("netatmoOAuthState")
    state.remove("refreshToken")
    state.remove("tokenExpiresAt")
    state.remove("oauthState")
    state.remove("authenticated")
    state.netatmoAuthenticated = false
}

void runPostAuthorizationSetup() {
    runStationsDataDiagnostic()
    runStationDiscovery()
    if (settings.useWebhooks == true) {
        syncWebhookRegistration()
    }
}

void runStationsDataDiagnostic() {
    Map result = apiRequest("GET", "/api/getstationsdata")

    if (!result.success) {
        String message = "Netatmo connection test failed${result.status ? ' with HTTP ' + result.status : ''}: ${result.error ?: 'unknown error'}"
        state.lastDiagnosticStatus = message
        log.error "Netatmo diagnostic ${message}"
        return
    }

    Map summary = summarizeStationsData(result.data)
    state.lastDiagnosticStatus = "Netatmo connection OK: ${summary.stationCount} station(s), ${summary.moduleCount} module(s) visible."
    log.info "Netatmo diagnostic succeeded: ${summary.stationCount} station(s), ${summary.moduleCount} module(s)"
    debugLog "Netatmo diagnostic summary: ${summary}"
}

void runFieldDiagnostic() {
    Map result = apiRequest("GET", "/api/getstationsdata")

    if (!result.success) {
        String message = "Field diagnostic failed${result.status ? ' with HTTP ' + result.status : ''}: ${result.error ?: 'unknown error'}"
        state.lastDiagnosticStatus = message
        log.error "Netatmo ${message}"
        return
    }

    Map normalized = normalizeStationData(result.data)
    state.lastDiscovery = normalized
    state.lastDiscoveryAt = now()
    state.lastFieldDiagnostic = buildFieldDiagnostic(result.data, normalized)
    state.lastFieldDiagnosticAt = now()
    Integer deviceCount = state.lastFieldDiagnostic?.devices instanceof List ? state.lastFieldDiagnostic.devices.size() : 0
    state.lastDiagnosticStatus = "Field diagnostic captured ${deviceCount} discovered device(s)."
    log.info "Netatmo field diagnostic captured ${deviceCount} discovered device(s)"
}

void clearFieldDiagnostic() {
    state.remove("lastFieldDiagnostic")
    state.remove("lastFieldDiagnosticAt")
    state.lastDiagnosticStatus = "Field diagnostic cleared."
    log.info "Netatmo field diagnostic cleared"
}

void runStationDiscovery() {
    Map result = apiRequest("GET", "/api/getstationsdata")

    if (!result.success) {
        String message = "Discovery failed${result.status ? ' with HTTP ' + result.status : ''}: ${result.error ?: 'unknown error'}"
        state.lastDiscoveryStatus = message
        log.error "Netatmo ${message}"
        return
    }

    Map discovery = normalizeStationData(result.data)
    state.lastDiscovery = discovery
    state.lastDiscoveryAt = now()

    if (discovery) {
        state.lastDiscoveryStatus = "Discovery found ${discovery.size()} supported or visible device(s)."
        log.info "Netatmo discovery found ${discovery.size()} device(s)"
    } else {
        state.lastDiscoveryStatus = "Discovery succeeded, but no stations or modules were found."
        log.warn "Netatmo discovery returned no devices"
    }
}

void syncSelectedSupportedDevices() {
    Map normalized = fetchAndNormalizeStations()
    if (normalized == null) {
        state.lastSupportedDeviceSyncStatus = "Supported device sync failed because station data could not be loaded."
        state.lastSupportedDeviceSyncAt = now()
        return
    }

    Map summary = createSelectedSupportedChildren(normalized)
    Integer updated = updateSelectedSupportedDevices(normalized)
    state.lastSupportedDeviceSyncAt = now()
    state.lastSupportedDeviceSyncStatus = "${summary.created} created, ${summary.existing} already existed, ${updated} updated."
    log.info "Netatmo supported device sync complete: ${summary.created} created, ${summary.existing} existing, ${updated} updated"
}

// The scheduled handler. Stands down while webhooks are keeping the devices current.
void poll() {
    // An install updated without clicking Done still runs the old 1-minute schedule
    if (migrateRemovedPollInterval()) {
        unschedule("poll")
        schedulePolling()
    }
    if (webhooksCoverPolling()) {
        state.lastPollAt = now()
        state.lastPollStatus = "Webhooks active"
        state.lastPollMessage = "Scheduled poll not needed: the latest device webhook arrived ${formatTimestamp(atomicState.webhookLastDeviceEventAt)}."
        debugLog "Netatmo scheduled poll skipped: webhooks are arriving"
        return
    }
    pollSafely()
}

void pollSafely() {
    try {
        pollInternal()
    } catch (Exception e) {
        state.lastPollAt = now()
        state.lastPollStatus = "Error"
        state.lastPollMessage = "Unexpected polling failure: ${exceptionSummary(e)}"
        log.error "Netatmo poll failed unexpectedly: ${exceptionSummary(e)}"
        debugLog "Netatmo poll exception details: ${e}"
    }
}

private void pollInternal() {
    if (state.netatmoAuthenticated != true) {
        state.lastPollAt = now()
        state.lastPollStatus = "Skipped"
        state.lastPollMessage = "Netatmo is not authenticated."
        log.warn "Netatmo poll skipped: app is not authenticated"
        return
    }

    if (!selectedDeviceDniList()) {
        state.lastPollAt = now()
        state.lastPollStatus = "Skipped"
        state.lastPollMessage = "No selected devices."
        debugLog "Netatmo poll skipped: no selected devices"
        return
    }

    if (rateLimited()) {
        state.lastPollAt = now()
        state.lastPollStatus = "Waiting"
        state.lastPollMessage = rateLimitText()
        debugLog "Netatmo poll skipped: waiting out the rate limit"
        return
    }

    Map normalized = fetchAndNormalizeStations()
    if (normalized == null) {
        state.lastPollAt = now()
        state.lastPollStatus = rateLimited() ? "Waiting" : "Error"
        state.lastPollMessage = rateLimited() ? rateLimitText() : "Station data could not be loaded."
        log.warn "Netatmo poll failed: station data could not be loaded"
        return
    }

    Integer updated = updateExistingSelectedSupportedDevices(normalized)
    state.lastPollAt = now()
    state.lastPollStatus = "OK"
    state.lastPollMessage = "Updated ${updated} existing selected child device(s)."
    debugLog "Netatmo poll complete: updated ${updated} child device(s)"
}

Integer updateExistingSelectedSupportedDevices(Map normalizedDevices = null) {
    Map normalized = normalizedDevices ?: cachedDiscovery()
    Integer updated = 0

    selectedDeviceDniList().each { dni ->
        Map normalizedDevice = normalized[dni] instanceof Map ? (Map)normalized[dni] : null
        if (!normalizedDevice) {
            debugLog "Netatmo poll skipped selected device ${dni}: not found in latest station data"
            return
        }

        if (!isSupportedChildClass(normalizedDevice.deviceClass as String)) {
            debugLog "Netatmo poll skipped selected device ${dni}: unsupported class ${normalizedDevice.deviceClass}"
            return
        }

        if (!getChildDevice(dni as String)) {
            debugLog "Netatmo poll skipped selected device ${dni}: child does not exist; run manual sync to create it"
            return
        }

        if (updateChildFromNormalizedData(dni as String, normalizedDevice)) {
            updated += 1
        }
    }

    return updated
}

Map fetchAndNormalizeStations() {
    Map result = apiRequest("GET", "/api/getstationsdata")

    if (!result.success) {
        String message = "Station load failed${result.status ? ' with HTTP ' + result.status : ''}: ${result.error ?: 'unknown error'}"
        if (result.status == 429 || rateLimited()) {
            log.warn "Netatmo ${message}"
        } else {
            log.error "Netatmo ${message}"
        }
        return null
    }

    Map normalized = normalizeStationData(result.data)
    stationCache[app.id] = [at: now(), data: normalized]
    atomicState.lastStationFetchAt = now()
    state.lastDiscovery = normalized
    state.lastDiscoveryAt = now()
    state.lastDiscoveryStatus = normalized ? "Discovery found ${normalized.size()} supported or visible device(s)." : "Discovery succeeded, but no stations or modules were found."
    return normalized
}

Map createSelectedSupportedChildren(Map normalizedDevices = null) {
    Map normalized = normalizedDevices ?: cachedDiscovery()
    List selectedDnis = selectedDeviceDniList()
    Integer created = 0
    Integer existing = 0

    if (!selectedDnis) {
        log.warn "Netatmo supported device sync skipped: no selected devices"
        return [created: created, existing: existing]
    }

    selectedDnis.each { dni ->
        Map normalizedDevice = normalized[dni] instanceof Map ? (Map)normalized[dni] : null
        if (!normalizedDevice) {
            log.warn "Selected Netatmo device ${dni} was not found in the latest discovery data"
            return
        }

        if (!isSupportedChildClass(normalizedDevice.deviceClass as String)) {
            log.warn "Selected Netatmo device ${dni} is ${normalizedDevice.deviceClass}; supported child classes are base, outdoor, indoor, rain, and wind"
            return
        }

        if (getChildDevice(dni as String)) {
            maybeSyncChildLabel(dni as String, normalizedDevice)
            existing += 1
            return
        }

        if (createChildDeviceForNormalizedDevice(normalizedDevice)) {
            created += 1
        }
    }

    return [created: created, existing: existing]
}

Boolean createChildDeviceForNormalizedDevice(Map deviceData) {
    if (!deviceData?.dni) {
        log.warn "Netatmo child creation skipped: normalized device data did not include a DNI"
        return false
    }

    if (!isSupportedChildClass(deviceData.deviceClass as String)) {
        log.warn "Netatmo child creation skipped for ${deviceData.dni}: unsupported device class ${deviceData.deviceClass}"
        return false
    }

    String dni = deviceData.dni as String
    String label = childLabelForDevice(deviceData)
    String driverName = driverNameForDeviceClass(deviceData.deviceClass as String)
    if (!driverName) {
        log.error "Netatmo child creation skipped for ${dni}: no driver mapping exists for device class ${deviceData.deviceClass}"
        return false
    }

    try {
        addChildDevice("brossow", driverName, dni, [
            name: label,
            label: label,
            isComponent: false
        ])
        log.info "Created ${driverName} child ${dni} (${label})"
        return true
    } catch (Exception e) {
        log.error "Failed to create ${driverName} child ${dni}: ${exceptionSummary(e)}"
        debugLog "Netatmo child creation exception details: ${e}"
        return false
    }
}

Integer updateSelectedSupportedDevices(Map normalizedDevices = null) {
    Map normalized = normalizedDevices ?: cachedDiscovery()
    Integer updated = 0

    selectedDeviceDniList().each { dni ->
        Map normalizedDevice = normalized[dni] instanceof Map ? (Map)normalized[dni] : null
        if (!normalizedDevice) {
            log.warn "Selected Netatmo device ${dni} was not found in the latest discovery data"
            return
        }

        if (!isSupportedChildClass(normalizedDevice.deviceClass as String)) {
            log.warn "Selected Netatmo device ${dni} is ${normalizedDevice.deviceClass}; supported child classes are base, outdoor, indoor, rain, and wind"
            return
        }

        if (updateChildFromNormalizedData(dni as String, normalizedDevice)) {
            updated += 1
        }
    }

    return updated
}

Boolean updateChildFromNormalizedData(String dni, Map normalizedDevice) {
    def child = getChildDevice(dni)
    if (!child) {
        log.warn "Cannot update Netatmo child ${dni}: child device does not exist"
        return false
    }

    try {
        child.updatedFromParent(normalizedDevice)
        debugLog "Updated Netatmo child ${dni} from normalized data"
        return true
    } catch (Exception e) {
        log.error "Failed to update Netatmo child ${dni}: ${exceptionSummary(e)}"
        debugLog "Netatmo child update exception details: ${e}"
        return false
    }
}

void refreshChild(String dni) {
    if (!dni) {
        log.warn "Netatmo child refresh skipped: DNI was not provided"
        return
    }

    Map cached = stationCache[app.id] as Map
    Boolean fresh = cached != null && now() - (cached.at as Long) < childRefreshCacheMs()
    Map normalized = fresh ? (Map)cached.data : fetchAndNormalizeStations()
    if (normalized == null) {
        log.warn "Netatmo child refresh failed for ${dni}: station data could not be loaded"
        return
    }

    Map normalizedDevice = normalized[dni] instanceof Map ? (Map)normalized[dni] : null
    if (!normalizedDevice) {
        log.warn "Netatmo child refresh could not find ${dni} in latest station data"
        return
    }

    if (!isSupportedChildClass(normalizedDevice.deviceClass as String)) {
        log.warn "Netatmo child refresh skipped for ${dni}: unsupported device class ${normalizedDevice.deviceClass}"
        return
    }

    updateChildFromNormalizedData(dni, normalizedDevice)
}

Map normalizeStationData(rawResponse) {
    Map payload = responseDataAsMap(rawResponse)
    Map body = payload.body instanceof Map ? (Map)payload.body : [:]
    List stations = body.devices instanceof List ? (List)body.devices : []
    Map normalized = [:]

    if (!stations) {
        debugLog "Netatmo normalizeStationData: no devices array found in response"
        return normalized
    }

    stations.each { station ->
        if (!(station instanceof Map)) {
            log.warn "Netatmo discovery skipped malformed station entry"
            return
        }

        Map stationMap = (Map)station
        String stationId = stringValue(stationMap._id)
        if (!stationId) {
            log.warn "Netatmo discovery skipped station without _id"
            return
        }

        String stationName = stringValue(stationMap.station_name) ?: stringValue(stationMap.module_name) ?: stringValue(stationMap.name) ?: "Netatmo Station ${stationId}"
        String baseType = stringValue(stationMap.type) ?: "NAMain"
        Map baseData = normalizeDeviceEntry(stationMap, stationId, stationId, baseType, stationName, stationName)
        normalized[baseData.dni] = baseData

        List modules = stationMap.modules instanceof List ? (List)stationMap.modules : []
        modules.each { module ->
            if (!(module instanceof Map)) {
                log.warn "Netatmo discovery skipped malformed module entry for station ${stationId}"
                return
            }

            Map moduleMap = (Map)module
            String moduleId = stringValue(moduleMap._id)
            if (!moduleId) {
                log.warn "Netatmo discovery skipped module without _id for station ${stationId}"
                return
            }

            String moduleType = stringValue(moduleMap.type) ?: "unknown"
            String moduleName = stringValue(moduleMap.module_name) ?: stringValue(moduleMap.name) ?: "${deviceClassForModuleType(moduleType).capitalize()} Module ${moduleId}"
            Map moduleData = normalizeDeviceEntry(moduleMap, stationId, moduleId, moduleType, stationName, moduleName)
            normalized[moduleData.dni] = moduleData
        }
    }

    return normalized
}

private Map normalizeDeviceEntry(Map source, String stationId, String moduleId, String moduleType, String stationName, String moduleName) {
    String deviceClass = deviceClassForModuleType(moduleType)
    if (deviceClass == "unknown") {
        log.warn "Netatmo discovery found unsupported module type ${moduleType} for ${stationId}/${moduleId}"
    }

    String dni = buildDni(stationId, moduleId)
    return [
        dni: dni,
        stationId: stationId,
        moduleId: moduleId,
        moduleType: moduleType,
        deviceClass: deviceClass,
        stationName: stationName,
        moduleName: moduleName,
        displayName: displayNameForDevice(stationName, moduleName, deviceClass),
        reachable: reachableFromSource(source),
        lastSeen: lastSeenFromSource(source),
        lastMessage: lastMessageFromSource(source),
        measurementTime: measurementTimeFromSource(source),
        units: currentUnitLabels(),
        dashboard: normalizeDashboard(source.dashboard_data instanceof Map ? (Map)source.dashboard_data : [:]),
        metadata: normalizeMetadata(source)
    ]
}

private Map normalizeDashboard(Map dashboard) {
    return [
        temperature: convertTemperature(numberValue(dashboard.Temperature)),
        minTemperature: convertTemperature(numberValue(dashboard.min_temp)),
        maxTemperature: convertTemperature(numberValue(dashboard.max_temp)),
        minTemperatureTime: safeEpochSecondsAsString(dashboard.date_min_temp),
        maxTemperatureTime: safeEpochSecondsAsString(dashboard.date_max_temp),
        humidity: numberValue(dashboard.Humidity),
        pressure: convertPressure(numberValue(dashboard.Pressure)),
        absolutePressure: convertPressure(numberValue(dashboard.AbsolutePressure)),
        co2: numberValue(dashboard.CO2),
        noise: numberValue(dashboard.Noise),
        soundPressureLevel: numberValue(dashboard.Noise),
        healthIndex: numberValue(dashboard.health_idx),
        rain: convertRain(numberValue(dashboard.Rain)),
        rainLastHour: convertRain(numberValue(dashboard.sum_rain_1)),
        rainToday: convertRain(numberValue(dashboard.sum_rain_24)),
        windStrength: convertWind(numberValue(dashboard.WindStrength)),
        windAngle: numberValue(dashboard.WindAngle),
        windDirection: windDirectionDisplay(numberValue(dashboard.WindAngle)),
        gustStrength: convertWind(numberValue(dashboard.GustStrength)),
        gustAngle: numberValue(dashboard.GustAngle),
        gustDirection: windDirectionDisplay(numberValue(dashboard.GustAngle)),
        maxWindStrength: convertWind(numberValue(dashboard.max_wind_str)),
        maxWindAngle: numberValue(dashboard.max_wind_angle),
        maxWindDirection: windDirectionDisplay(numberValue(dashboard.max_wind_angle)),
        dateMaxWindStrength: safeEpochSecondsAsString(dashboard.date_max_wind_str),
        tempTrend: stringValue(dashboard.temp_trend),
        pressureTrend: stringValue(dashboard.pressure_trend)
    ]
}

private Map normalizeMetadata(Map source) {
    return [
        batteryPercent: numberValue(source.battery_percent),
        batteryVp: numberValue(source.battery_vp),
        rfStatus: numberValue(source.rf_status),
        wifiStatus: numberValue(source.wifi_status),
        firmware: numberValue(source.firmware),
        dataTypes: dataTypesFromSource(source),
        placeCity: placeStringFromSource(source, "city"),
        placeAltitude: placeNumberFromSource(source, "altitude"),
        placeTimezone: placeStringFromSource(source, "timezone")
    ]
}

private Map currentUnitLabels() {
    String temp = effectiveTemperatureUnitPreference()
    String pressure = effectivePressureUnitPreference()
    String rain = effectiveRainUnitPreference()
    String wind = effectiveWindUnitPreference()

    return [
        temperature: temp == "F" ? "F" : "C",
        pressure: pressure == "inHg" ? "inHg" : "hPa",
        rain: rain == "in" ? "in" : "mm",
        wind: windUnitLabel(wind)
    ]
}

private String unitPreferenceSummaryText() {
    Map units = currentUnitLabels()
    String tempPreference = settings.temperatureUnitPreference ?: "location"
    String tempText = tempPreference == "location" ? "Hubitat location default (${units.temperature})" : units.temperature
    return "temperature ${tempText}; pressure ${units.pressure}; rain ${units.rain}; wind ${units.wind}; wind direction ${windDirectionPreferenceLabel()}"
}

private String effectiveTemperatureUnitPreference() {
    String preference = settings.temperatureUnitPreference ?: "location"
    if (preference == "F" || preference == "C") {
        return preference
    }

    return location?.temperatureScale == "F" ? "F" : "C"
}

private String effectivePressureUnitPreference() {
    return settings.pressureUnitPreference == "inHg" ? "inHg" : "hpa"
}

private String effectiveRainUnitPreference() {
    return settings.rainUnitPreference == "in" ? "in" : "mm"
}

private String effectiveWindUnitPreference() {
    String preference = settings.windUnitPreference
    return preference in ["kmh", "mph", "ms", "kn"] ? preference : defaultWindUnitPreference()
}

private String defaultWindUnitPreference() {
    return location?.temperatureScale == "F" ? "mph" : "kmh"
}

private String windUnitLabel(String unitPreference) {
    switch (unitPreference) {
        case "mph":
            return "mph"
        case "ms":
            return "m/s"
        case "kn":
            return "kn"
        default:
            return "km/h"
    }
}

// Netatmo getstationsdata source units are treated as C, hPa/mbar, mm, and km/h.
private BigDecimal convertTemperature(BigDecimal celsiusValue) {
    if (celsiusValue == null) {
        return null
    }

    BigDecimal value = celsiusValue
    if (effectiveTemperatureUnitPreference() == "F") {
        value = (celsiusValue * new BigDecimal("9") / new BigDecimal("5")) + new BigDecimal("32")
    }
    return roundNumber(value, 1)
}

private BigDecimal convertPressure(BigDecimal hpaValue) {
    if (hpaValue == null) {
        return null
    }

    if (effectivePressureUnitPreference() == "inHg") {
        return roundNumber(hpaValue * new BigDecimal("0.0295299830714"), 2)
    }
    return roundNumber(hpaValue, 1)
}

private BigDecimal convertRain(BigDecimal mmValue) {
    if (mmValue == null) {
        return null
    }

    if (effectiveRainUnitPreference() == "in") {
        BigDecimal inches = mmValue * new BigDecimal("0.0393700787")
        return roundNumber(inches, inches > BigDecimal.ZERO && inches < new BigDecimal("0.1") ? 3 : 2)
    }
    return roundNumber(mmValue, mmValue > BigDecimal.ZERO && mmValue < BigDecimal.ONE ? 2 : 1)
}

private BigDecimal convertWind(BigDecimal kmhValue) {
    if (kmhValue == null) {
        return null
    }

    String unitPreference = effectiveWindUnitPreference()
    if (unitPreference == "mph") {
        return roundNumber(kmhValue * new BigDecimal("0.6213711922"), 1)
    }
    if (unitPreference == "ms") {
        return roundNumber(kmhValue * new BigDecimal("0.2777777778"), 1)
    }
    if (unitPreference == "kn") {
        return roundNumber(kmhValue * new BigDecimal("0.539956803"), 1)
    }
    return roundNumber(kmhValue, 1)
}

private String effectiveWindDirectionDisplayPreference() {
    String preference = settings.windDirectionDisplayPreference ?: "both"
    return preference in ["angle", "cardinal", "both"] ? preference : "both"
}

private String windDirectionPreferenceLabel() {
    switch (effectiveWindDirectionDisplayPreference()) {
        case "angle":
            return "numeric angle"
        case "cardinal":
            return "text direction"
        default:
            return "angle and text direction"
    }
}

private String windDirectionDisplay(BigDecimal angleValue) {
    if (angleValue == null) {
        return null
    }

    String angleText = "${formatAngleValue(angleValue)}°"
    String cardinal = windCardinalDirection(angleValue)
    switch (effectiveWindDirectionDisplayPreference()) {
        case "angle":
            return angleText
        case "cardinal":
            return cardinal
        default:
            return "${angleText} ${cardinal}"
    }
}

private String windCardinalDirection(BigDecimal angleValue) {
    if (angleValue == null) {
        return null
    }

    List labels = ["N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW"]
    BigDecimal normalized = angleValue.remainder(new BigDecimal("360"))
    if (normalized < BigDecimal.ZERO) {
        normalized += new BigDecimal("360")
    }
    Integer index = ((normalized + new BigDecimal("11.25")) / new BigDecimal("22.5")).setScale(0, BigDecimal.ROUND_FLOOR) as Integer
    return labels[index % 16]
}

private String formatAngleValue(BigDecimal angleValue) {
    BigDecimal rounded = roundNumber(angleValue, 1)
    return rounded.stripTrailingZeros().toPlainString()
}

private BigDecimal roundNumber(BigDecimal value, Integer scale) {
    return value == null ? null : value.setScale(scale, BigDecimal.ROUND_HALF_UP)
}

private Map cachedDiscovery() {
    return state.lastDiscovery instanceof Map ? (Map)state.lastDiscovery : [:]
}

private Map discoverySelectionOptions(Map discovery) {
    Map options = [:]
    discovery.each { dni, device ->
        if (device instanceof Map) {
            options[dni] = "${device.displayName} (${device.deviceClass}, ${device.moduleType})"
        }
    }
    return options.sort { a, b -> a.value <=> b.value }
}

private Map buildFieldDiagnostic(Object rawResponse, Map normalized) {
    Map payload = responseDataAsMap(rawResponse)
    Map body = payload.body instanceof Map ? (Map)payload.body : [:]
    List stations = body.devices instanceof List ? (List)body.devices : []
    List devices = []

    stations.each { station ->
        if (!(station instanceof Map)) {
            return
        }

        Map stationMap = (Map)station
        String stationId = stringValue(stationMap._id)
        if (stationId) {
            devices << diagnosticForRawDevice(stationMap, normalized, stationId, stationId, stringValue(stationMap.type) ?: "NAMain")
        }

        List modules = stationMap.modules instanceof List ? (List)stationMap.modules : []
        modules.each { module ->
            if (!(module instanceof Map)) {
                return
            }

            Map moduleMap = (Map)module
            String moduleId = stringValue(moduleMap._id)
            String moduleType = stringValue(moduleMap.type) ?: "unknown"
            if (stationId && moduleId) {
                devices << diagnosticForRawDevice(moduleMap, normalized, stationId, moduleId, moduleType)
            }
        }
    }

    return [
        generatedAt: now(),
        unitPreferences: unitPreferenceSummaryText(),
        devices: devices
    ]
}

private Map diagnosticForRawDevice(Map rawDevice, Map normalized, String stationId, String moduleId, String moduleType) {
    String dni = buildDni(stationId, moduleId)
    Map normalizedDevice = normalized[dni] instanceof Map ? (Map)normalized[dni] : [:]
    Map dashboard = normalizedDevice.dashboard instanceof Map ? (Map)normalizedDevice.dashboard : [:]
    Map metadata = normalizedDevice.metadata instanceof Map ? (Map)normalizedDevice.metadata : [:]
    Map units = normalizedDevice.units instanceof Map ? (Map)normalizedDevice.units : currentUnitLabels()
    Map rawDashboard = rawDevice.dashboard_data instanceof Map ? (Map)rawDevice.dashboard_data : [:]
    Map expected = expectedFieldsForDeviceClass(normalizedDevice.deviceClass as String)

    return [
        displayName: normalizedDevice.displayName ?: stringValue(rawDevice.module_name) ?: stringValue(rawDevice.station_name) ?: dni,
        dni: dni,
        moduleType: moduleType,
        deviceClass: normalizedDevice.deviceClass ?: deviceClassForModuleType(moduleType),
        reachable: normalizedDevice.reachable,
        lastSeen: normalizedDevice.lastSeen,
        measurementTime: normalizedDevice.measurementTime,
        lastMessage: normalizedDevice.lastMessage,
        units: units,
        rawDeviceKeys: rawDevice.keySet().collect { it as String }.sort(),
        rawMetadataValues: diagnosticRawMetadataValues(rawDevice),
        rawDashboardKeys: rawDashboard.keySet().collect { it as String }.sort(),
        normalizedDashboardPresent: presentKeys(dashboard),
        normalizedDashboardValues: diagnosticDashboardValues(dashboard, units),
        normalizedMetadataPresent: presentKeys(metadata),
        normalizedMetadataValues: diagnosticMetadataValues(metadata),
        expectedDashboardFields: expected.dashboard,
        expectedMetadataFields: expected.metadata,
        missingDashboardFields: missingKeys(dashboard, expected.dashboard),
        missingMetadataFields: missingKeys(metadata, expected.metadata)
    ]
}

private Map expectedFieldsForDeviceClass(String deviceClass) {
    switch (deviceClass) {
        case "base":
            return [dashboard: ["temperature", "minTemperature", "maxTemperature", "minTemperatureTime", "maxTemperatureTime", "humidity", "pressure", "absolutePressure", "co2", "noise", "soundPressureLevel", "tempTrend", "pressureTrend"], metadata: ["wifiStatus", "firmware"]]
        case "outdoor":
            return [dashboard: ["temperature", "minTemperature", "maxTemperature", "minTemperatureTime", "maxTemperatureTime", "humidity", "tempTrend"], metadata: ["batteryPercent", "rfStatus", "firmware"]]
        case "indoor":
            return [dashboard: ["temperature", "minTemperature", "maxTemperature", "minTemperatureTime", "maxTemperatureTime", "humidity", "co2", "tempTrend"], metadata: ["batteryPercent", "rfStatus", "firmware"]]
        case "rain":
            return [dashboard: ["rain", "rainLastHour", "rainToday"], metadata: ["batteryPercent", "rfStatus", "firmware"]]
        case "wind":
            return [dashboard: ["windStrength", "windAngle", "windDirection", "gustStrength", "gustAngle", "gustDirection", "maxWindStrength", "maxWindAngle", "maxWindDirection", "dateMaxWindStrength"], metadata: ["batteryPercent", "rfStatus", "firmware"]]
        default:
            return [dashboard: [], metadata: []]
    }
}

private List presentKeys(Map source) {
    return (source ?: [:]).findAll { key, value -> value != null }.keySet().collect { it as String }.sort()
}

private List diagnosticDashboardValues(Map dashboard, Map units) {
    List values = []
    Map unitByField = [
        temperature: units.temperature,
        minTemperature: units.temperature,
        maxTemperature: units.temperature,
        pressure: units.pressure,
        absolutePressure: units.pressure,
        rain: units.rain,
        rainLastHour: units.rain,
        rainToday: units.rain,
        windStrength: units.wind,
        gustStrength: units.wind,
        maxWindStrength: units.wind,
        humidity: "%",
        co2: "ppm",
        noise: "dB",
        soundPressureLevel: "dB",
        windAngle: "degrees",
        gustAngle: "degrees",
        maxWindAngle: "degrees"
    ]

    (dashboard ?: [:]).findAll { key, value -> value != null }.keySet().collect { it as String }.sort().each { key ->
        String unit = unitByField[key]
        values << "${key}=${dashboard[key]}${unit ? ' ' + unit : ''}"
    }
    return values
}

private List diagnosticMetadataValues(Map metadata) {
    List values = []
    Map unitByField = [
        batteryPercent: "%",
        placeAltitude: "m"
    ]

    (metadata ?: [:]).findAll { key, value -> value != null }.keySet().collect { it as String }.sort().each { key ->
        String unit = unitByField[key]
        values << "${key}=${metadata[key]}${unit ? ' ' + unit : ''}"
    }
    return values
}

private List diagnosticRawMetadataValues(Map rawDevice) {
    List keys = ["battery_percent", "battery_vp", "rf_status", "wifi_status", "firmware", "last_message", "last_seen", "reachable", "data_type"]
    List values = []
    keys.each { key ->
        if (rawDevice?.containsKey(key) && rawDevice[key] != null) {
            values << "${key}=${rawDevice[key]}"
        }
    }

    Map place = rawDevice?.place instanceof Map ? (Map)rawDevice.place : [:]
    ["city", "altitude", "timezone"].each { key ->
        if (place.containsKey(key) && place[key] != null) {
            values << "place.${key}=${place[key]}"
        }
    }
    return values
}

private List missingKeys(Map source, List expectedKeys) {
    return (expectedKeys ?: []).findAll { key -> !source.containsKey(key) || source[key] == null }
}

private String discoveryDisplayHtml(Map discovery) {
    if (!discovery) {
        return "No discovered devices."
    }

    Map grouped = [:]
    discovery.each { dni, device ->
        if (device instanceof Map) {
            String stationName = device.stationName ?: "Unknown Station"
            if (!(grouped[stationName] instanceof List)) {
                grouped[stationName] = []
            }
            grouped[stationName] << device
        }
    }

    String html = ""
    grouped.keySet().sort().each { stationName ->
        html += "<p><strong>${escapeHtml(stationName as String)}</strong></p><ul>"
        grouped[stationName].sort { a, b -> (a.displayName ?: "") <=> (b.displayName ?: "") }.each { device ->
            html += "<li>${escapeHtml(device.displayName as String)} - ${escapeHtml(device.deviceClass as String)} / ${escapeHtml(device.moduleType as String)} - <code>${escapeHtml(device.dni as String)}</code></li>"
        }
        html += "</ul>"
    }
    return html
}

private String fieldDiagnosticDisplayHtml(Map diagnostic) {
    List devices = diagnostic.devices instanceof List ? (List)diagnostic.devices : []
    if (!devices) {
        return "No field diagnostic data is available."
    }

    String generated = diagnostic.generatedAt ? formatTimestamp(diagnostic.generatedAt) : "unknown"
    String html = "<p><strong>Available field diagnostic</strong><br>Generated: ${escapeHtml(generated)}</p>"
    html += "<p>Active unit preferences: ${escapeHtml(valueText(diagnostic.unitPreferences))}</p>"
    html += "<p>lastSeen and lastMessage are module communication timestamps. measurementTime is the timestamp of the latest dashboard reading. Base stations may not provide lastSeen or lastMessage.</p>"
    devices.sort { a, b -> (a.displayName ?: "") <=> (b.displayName ?: "") }.each { device ->
        html += "<p><strong>${escapeHtml(device.displayName as String)}</strong><br>"
        html += "DNI: <code>${escapeHtml(device.dni as String)}</code><br>"
        html += "Type/Class: ${escapeHtml(device.moduleType as String)} / ${escapeHtml(device.deviceClass as String)}<br>"
        html += "Reachable: ${escapeHtml(valueText(device.reachable))}<br>"
        html += "Last seen: ${escapeHtml(formatDiagnosticEpochSeconds(device, 'lastSeen'))}<br>"
        html += "Last message: ${escapeHtml(formatDiagnosticEpochSeconds(device, 'lastMessage'))}<br>"
        html += "Measurement time: ${escapeHtml(valueText(device.measurementTime))}<br>"
        html += "Raw device keys: ${escapeHtml(listText(device.rawDeviceKeys))}<br>"
        html += "Raw metadata values: ${escapeHtml(listText(device.rawMetadataValues))}<br>"
        html += "Raw dashboard_data keys: ${escapeHtml(listText(device.rawDashboardKeys))}<br>"
        html += "Normalized dashboard values present: ${escapeHtml(listText(device.normalizedDashboardPresent))}<br>"
        html += "Normalized dashboard values: ${escapeHtml(listText(device.normalizedDashboardValues))}<br>"
        html += "Normalized metadata values present: ${escapeHtml(listText(device.normalizedMetadataPresent))}<br>"
        html += "Normalized metadata values: ${escapeHtml(listText(device.normalizedMetadataValues))}<br>"
        html += "Expected dashboard fields: ${escapeHtml(listText(device.expectedDashboardFields))}<br>"
        html += "Expected metadata fields: ${escapeHtml(listText(device.expectedMetadataFields))}<br>"
        html += "Missing/null dashboard fields: ${escapeHtml(listText(device.missingDashboardFields))}<br>"
        html += "Missing/null metadata fields: ${escapeHtml(listText(device.missingMetadataFields))}</p>"
    }
    return html
}

private String listText(Object value) {
    if (value instanceof List) {
        return value ? value.join(", ") : "none"
    }
    return value == null ? "none" : value as String
}

private String valueText(Object value) {
    return value == null ? "unknown" : value as String
}

private String formatEpochSecondsForDisplay(Object value) {
    Long seconds = safeLong(value)
    if (seconds == null) {
        return "unknown"
    }

    try {
        return new Date(seconds * 1000L).format("yyyy-MM-dd HH:mm:ss z", location?.timeZone ?: TimeZone.getDefault())
    } catch (Exception e) {
        return value as String
    }
}

private String formatDiagnosticEpochSeconds(Map device, String key) {
    Object value = device ? device[key] : null
    if (value == null && device?.deviceClass == "base" && (key == "lastSeen" || key == "lastMessage")) {
        return "Not provided"
    }

    return formatEpochSecondsForDisplay(value)
}

private List selectedDeviceDniList() {
    def selected = settings.selectedDeviceDnis
    if (selected == null) {
        return []
    }

    if (selected instanceof List) {
        return selected.findAll { it != null }.collect { it as String }
    }

    return [selected as String]
}

private String childLabelForDevice(Map deviceData) {
    String fallback = driverNameForDeviceClass(deviceData.deviceClass as String) ?: "Netatmo Device"
    return stringValue(deviceData.displayName) ?: stringValue(deviceData.moduleName) ?: stringValue(deviceData.stationName) ?: fallback
}

private void maybeSyncChildLabel(String dni, Map deviceData) {
    if (settings.syncLabels != true) {
        return
    }

    def child = getChildDevice(dni)
    if (!child) {
        return
    }

    String label = childLabelForDevice(deviceData)
    try {
        child.setLabel(label)
        debugLog "Synced Netatmo child label for ${dni} to ${label}"
    } catch (Exception e) {
        log.warn "Could not sync Netatmo child label for ${dni}: ${exceptionSummary(e)}"
    }
}

private Boolean isSupportedChildClass(String deviceClass) {
    return deviceClass in ["base", "outdoor", "indoor", "rain", "wind"]
}

private String driverNameForDeviceClass(String deviceClass) {
    switch (deviceClass) {
        case "base":
            return "Netatmo Weather Base Station"
        case "outdoor":
            return "Netatmo Weather Outdoor Module"
        case "indoor":
            return "Netatmo Weather Indoor Module"
        case "rain":
            return "Netatmo Weather Rain Gauge"
        case "wind":
            return "Netatmo Weather Wind Gauge"
        default:
            return null
    }
}

private Map summarizeStationsData(Object data) {
    Map payload = data instanceof Map ? (Map)data : [:]
    Map body = payload.body instanceof Map ? (Map)payload.body : [:]
    List devices = body.devices instanceof List ? (List)body.devices : []

    Integer moduleCount = 0
    devices.each { device ->
        if (device instanceof Map && device.modules instanceof List) {
            moduleCount += device.modules.size()
        }
    }

    return [stationCount: devices.size(), moduleCount: moduleCount]
}

private Map tokenRequestParams(Map body) {
    return [
        uri: "${netatmoApiBaseUrl()}${netatmoTokenPath()}",
        requestContentType: "application/x-www-form-urlencoded",
        contentType: "application/json",
        timeout: 20,
        body: body
    ]
}

private Boolean storeTokenData(Map tokenData) {
    if (!tokenData?.access_token || !tokenData?.refresh_token) {
        log.error "Netatmo token response did not contain both access_token and refresh_token"
        return false
    }

    Integer expiresIn = safeInteger(tokenData.expires_in) ?: 0
    if (expiresIn <= 0) {
        log.warn "Netatmo token response did not include a valid expires_in value; using 3600 seconds"
        expiresIn = 3600
    }

    saveTokens(tokenData.access_token as String, tokenData.refresh_token as String, now() + (expiresIn * 1000L))
    state.netatmoAuthenticated = true
    return true
}

// ── Token store (see tokenCache above) ───────────────────────────────────────

private Map tokenSet() {
    Map tokens = tokenCache[app.id] as Map
    if (tokens == null) {
        tokens = [access: atomicState.netatmoAccessToken as String,
                  refresh: atomicState.netatmoRefreshToken as String,
                  expiresAt: safeLong(atomicState.netatmoTokenExpiresAt)]
        tokenCache[app.id] = tokens
    }
    return tokens
}

private String netatmoAccessToken() { return tokenSet().access as String }
private String netatmoRefreshToken() { return tokenSet().refresh as String }
private Long netatmoTokenExpiresAt() { return tokenSet().expiresAt as Long }

private void saveTokens(String access, String refresh, Long expiresAt) {
    tokenCache[app.id] = [access: access, refresh: refresh, expiresAt: expiresAt]
    atomicState.netatmoAccessToken = access
    atomicState.netatmoRefreshToken = refresh
    atomicState.netatmoTokenExpiresAt = expiresAt
    // This execution's own state copy gets the same values, so saving it when the
    // execution ends can't put the previous tokens back.
    state.netatmoAccessToken = access
    state.netatmoRefreshToken = refresh
    state.netatmoTokenExpiresAt = expiresAt
}

private void forgetTokens() {
    tokenCache.remove(app.id)
    ["netatmoAccessToken", "netatmoRefreshToken", "netatmoTokenExpiresAt"].each { key ->
        atomicState.remove(key)
        state.remove(key)
    }
}

private void migrateNetatmoTokenState() {
    if (!netatmoAccessToken() && state.accessToken && state.hubitatEndpointAccessToken && state.accessToken != state.hubitatEndpointAccessToken) {
        saveTokens(state.accessToken as String, netatmoRefreshToken(), netatmoTokenExpiresAt())
        debugLog "Migrated Netatmo access token away from Hubitat endpoint token state"
    }

    if (!netatmoRefreshToken() && state.refreshToken) {
        saveTokens(netatmoAccessToken(), state.refreshToken as String, netatmoTokenExpiresAt())
        state.remove("refreshToken")
        debugLog "Migrated Netatmo refresh token to netatmo-specific state"
    }

    if (!netatmoTokenExpiresAt() && state.tokenExpiresAt) {
        saveTokens(netatmoAccessToken(), netatmoRefreshToken(), safeLong(state.tokenExpiresAt))
        state.remove("tokenExpiresAt")
        debugLog "Migrated Netatmo token expiry to netatmo-specific state"
    }

    if (!state.netatmoOAuthState && state.oauthState) {
        state.netatmoOAuthState = state.oauthState
        state.remove("oauthState")
        debugLog "Migrated Netatmo OAuth state to netatmo-specific state"
    }

    if (state.netatmoAuthenticated == null && state.authenticated != null) {
        state.netatmoAuthenticated = state.authenticated
        state.remove("authenticated")
        debugLog "Migrated Netatmo authenticated flag to netatmo-specific state"
    }
}

private String callbackUrl() {
    if (!ensureEndpointAccessToken()) {
        return ""
    }
    return "${getFullApiServerUrl()}/oauth/callback?access_token=${state.hubitatEndpointAccessToken}"
}

// ── Webhooks ─────────────────────────────────────────────────────────────────
// An event wakes the normal read of station data rather than supplying values itself:
// Netatmo doesn't document what a weather device_event contains, so nothing here depends
// on it beyond the fields its docs promise for every event. The endpoint must answer
// within 5 seconds, so it only ever schedules work.

private String webhookUrl() {
    if (!ensureEndpointAccessToken()) {
        return ""
    }
    return "${getFullApiServerUrl()}/webhook?access_token=${state.hubitatEndpointAccessToken}"
}

void syncWebhookRegistration() {
    if (state.netatmoAuthenticated != true) {
        return
    }

    if (settings.useWebhooks == true) {
        registerWebhook()
    } else if (atomicState.webhookRegistered == true) {
        unregisterWebhook()
    }
}

private void registerWebhook() {
    atomicState.remove("webhookBlockers")
    String url = webhookUrl()
    if (!url) {
        setWebhookStatus(false, "Webhooks are off: Hubitat app OAuth is not enabled.")
        return
    }

    Map existing = apiRequest("GET", webhooksPath())
    if (!existing.success) {
        setWebhookStatus(false, "Could not check Netatmo's webhook list. ${webhookFailureText(existing)}")
        return
    }

    List urls = registeredWebhookUrls(existing.data)
    if (urls.contains(url)) {
        setWebhookStatus(true, "Registered with Netatmo.")
        return
    }

    Map added = apiRequest("POST", webhooksPath(), [:], [url: url])
    if (added.success) {
        setWebhookStatus(true, "Registered with Netatmo.")
        log.info "Netatmo webhook registered"
        return
    }

    // Netatmo keeps one address per account, so after a move to a new hub the old hub's
    // address can hold the slot. The URL alone can't tell a retired hub from one that
    // still runs this app (a backup restored onto a second hub has the same app ID and
    // token), so nothing is removed here: the page offers a Replace button instead.
    List others = urls.findAll { it != url }
    if (added.status == 409 && others) {
        atomicState.webhookBlockers = others.collect { [id: webhookFingerprint(it), label: describeWebhookUrl(it)] }
        setWebhookStatus(false, "Netatmo did not accept the webhook: it keeps one address per account, and another address already has it (HTTP 409).")
        log.warn "Netatmo webhook not registered: Netatmo already has ${webhookBlockerLabels()}"
    } else {
        setWebhookStatus(false, "Netatmo did not accept the webhook. ${webhookFailureText(added)}")
    }
}

// The Replace button: swaps the addresses the page described for this hub's, in one PUT
// (Netatmo's "replace all webhooks"), so there's no moment with neither registered.
// Only addresses seen when the page was shown are replaced; if the list has changed since,
// it's checked again and the page shows what's there now.
void replaceBlockingWebhooks() {
    if (state.netatmoAuthenticated != true || settings.useWebhooks != true) {
        return
    }
    String url = webhookUrl()
    if (!url) {
        setWebhookStatus(false, "Webhooks are off: Hubitat app OAuth is not enabled.")
        return
    }

    List known = webhookBlockers().collect { it.id }
    Map existing = apiRequest("GET", webhooksPath())
    if (!existing.success) {
        setWebhookStatus(false, "Could not check Netatmo's webhook list. ${webhookFailureText(existing)}")
        return
    }

    List urls = registeredWebhookUrls(existing.data)
    List replaced = urls.findAll { it != url && known.contains(webhookFingerprint(it)) }
    if (!replaced) {
        registerWebhook()
        return
    }

    String labels = replaced.collect { describeWebhookUrl(it) }.join("; ")
    List keep = urls.findAll { it != url && !replaced.contains(it) }
    Map put = apiRequest("PUT", webhooksPath(), [:], (keep + [url]).collect { [url: it] })
    if (put.success) {
        atomicState.remove("webhookBlockers")
        setWebhookStatus(true, "Registered with Netatmo, in place of ${labels}.")
        log.info "Netatmo webhook registered in place of ${labels}"
    } else {
        setWebhookStatus(false, "Netatmo did not accept the replacement. ${webhookFailureText(put)}")
    }
}

private List webhookBlockers() {
    return atomicState.webhookBlockers instanceof List ? (List)atomicState.webhookBlockers : []
}

private String webhookBlockerLabels() {
    return webhookBlockers().collect { it.label }.join("; ")
}

// A short fingerprint, so the page can name what it will replace without keeping another
// hub's address, and its access token, in this app's state.
private String webhookFingerprint(String url) {
    return java.security.MessageDigest.getInstance("SHA-256").digest(url.getBytes("UTF-8")).encodeHex().toString().substring(0, 16)
}

// Says what an address is without showing it: it carries that endpoint's access token.
private String describeWebhookUrl(String other) {
    Map mine = hubitatEndpointParts(getFullApiServerUrl() as String)
    Map theirs = hubitatEndpointParts(other)
    if (mine && theirs && mine.host == theirs.host) {
        String hub = theirs.hub.length() > 4 ? theirs.hub.substring(theirs.hub.length() - 4) : theirs.hub
        if (theirs.hub != mine.hub && theirs.app == mine.app) {
            return "this integration on another Hubitat hub (hub ID ending ${hub}), most likely a hub you moved from"
        }
        if (theirs.hub != mine.hub) {
            return "a Hubitat app on another hub (hub ID ending ${hub}, app ID ${theirs.app})"
        }
        return "app ID ${theirs.app} on this hub, most likely an earlier install of this integration"
    }
    def host = other =~ /^[a-zA-Z][a-zA-Z0-9+.-]*:\/\/(?:[^\/?#@]*@)?([^\/?#:]+)/
    return host.find() ? "an address at ${host.group(1)}" : "an address that isn't this hub's"
}

private Map hubitatEndpointParts(String url) {
    def m = (url ?: "") =~ /^https?:\/\/([^\/?#]+)\/api\/([^\/?#]+)\/apps\/(\d+)(?:[\/?#]|$)/
    return m.find() ? [host: m.group(1).toLowerCase(), hub: m.group(2), app: m.group(3)] : null
}

String webhookReplaceText() {
    List blockers = webhookBlockers()
    if (!blockers || settings.useWebhooks != true || atomicState.webhookRegistered == true || state.netatmoAuthenticated != true) {
        return null
    }
    return "<b>Netatmo already has another webhook address for your account:</b> ${escapeHtml(webhookBlockerLabels())}. " +
        "This usually happens after moving to a new hub, because Netatmo still has the old hub's address. " +
        "If that hub no longer runs this integration, replace the address with this hub's. " +
        "If it still does, replacing it moves the webhooks here and that hub carries on with polling alone."
}

// Netatmo's DELETE removes every webhook on the account, so another hub's stays put by
// removing only this one when others exist.
private void unregisterWebhook() {
    atomicState.remove("webhookBlockers")
    String url = webhookUrl()
    Map existing = apiRequest("GET", webhooksPath())
    if (!existing.success) {
        setWebhookStatus(atomicState.webhookRegistered == true, "Could not remove the webhook. ${webhookFailureText(existing)}")
        return
    }

    List urls = registeredWebhookUrls(existing.data)
    if (!urls.contains(url)) {
        setWebhookStatus(false, "Off.")
        return
    }

    List remaining = urls.findAll { it != url }
    Map removed = remaining
        ? apiRequest("PUT", webhooksPath(), [:], remaining.collect { [url: it] })
        : apiRequest("DELETE", webhooksPath())
    if (removed.success) {
        setWebhookStatus(false, "Off.")
        log.info "Netatmo webhook removed"
    } else {
        setWebhookStatus(true, "Could not remove the webhook. ${webhookFailureText(removed)}")
    }
}

private List registeredWebhookUrls(Object data) {
    Map payload = responseDataAsMap(data)
    List hooks = payload.body instanceof List ? (List)payload.body : []
    return hooks.findAll { it instanceof Map && it.url }.collect { it.url as String }
}

private void setWebhookStatus(Boolean registered, String message) {
    atomicState.webhookRegistered = registered
    atomicState.webhookStatus = message
}

private String webhookFailureText(Map result) {
    switch (result.status) {
        case 400:
            return "It refused this hub's address (HTTP 400)."
        case 403:
            return "It says this Netatmo application isn't allowed to use webhooks (HTTP 403)."
        case 409:
            return "This Netatmo application has reached its webhook limit (HTTP 409)."
        default:
            return (result.error ?: "HTTP ${result.status}") as String
    }
}

String webhookStatusText() {
    if (settings.useWebhooks != true && atomicState.webhookRegistered != true && !atomicState.webhookStatus) {
        return "Off. After turning this on, click Done to register with Netatmo."
    }

    List parts = [atomicState.webhookStatus ?: "Click Done to register with Netatmo."]
    if (atomicState.webhookLastEventAt) {
        parts << "Latest webhook ${formatTimestamp(atomicState.webhookLastEventAt)} (${atomicState.webhookLastEventType})."
    } else if (atomicState.webhookRegistered == true) {
        parts << "No webhooks received yet; polling continues in the meantime."
    }
    if (atomicState.webhookRejectedCount) {
        parts << "Rejected ${atomicState.webhookRejectedCount} with a bad or missing signature, the latest ${formatTimestamp(atomicState.webhookLastRejectedAt)}."
    }
    return parts.join(" ")
}

def webhookEvent() {
    String rawBody = request?.body == null ? "" : request.body as String

    if (!webhookSignatureValid(rawBody, webhookRequestHeader("X-Netatmo-secret"))) {
        atomicState.webhookRejectedCount = (safeInteger(atomicState.webhookRejectedCount) ?: 0) + 1
        atomicState.webhookLastRejectedAt = now()
        log.warn "Netatmo webhook rejected: bad or missing signature"
        return webhookResponse(401)
    }

    // Still answered with 200 when switched off, so Netatmo doesn't suspend the endpoint
    // over a webhook that couldn't be removed.
    if (settings.useWebhooks != true) {
        return webhookResponse(200)
    }

    Map payload = null
    try {
        Object parsed = parseJson(rawBody)
        payload = parsed instanceof Map ? (Map)parsed : null
    } catch (Exception e) {
        debugLog "Netatmo webhook body could not be parsed: ${exceptionSummary(e)}"
    }

    if (payload == null) {
        log.warn "Netatmo webhook ignored: the body wasn't a JSON object"
        return webhookResponse(200)
    }

    handleWebhookPayload(payload)
    return webhookResponse(200)
}

private webhookResponse(Integer status) {
    return render(contentType: "application/json", data: "{}", status: status)
}

private String webhookRequestHeader(String name) {
    Map headers = request?.headers instanceof Map ? (Map)request.headers : [:]
    def entry = headers.find { key, value -> (key as String).equalsIgnoreCase(name) }
    def value = entry?.value
    return value instanceof List ? (value ? value[0] as String : null) : value as String
}

private Boolean webhookSignatureValid(String rawBody, String signature) {
    String secret = settings.clientSecret?.trim()
    if (!signature || !secret) {
        return false
    }

    javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256")
    mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes("UTF-8"), "HmacSHA256"))
    String expected = mac.doFinal(rawBody.getBytes("UTF-8")).encodeHex().toString()
    return java.security.MessageDigest.isEqual(expected.getBytes("UTF-8"), signature.trim().toLowerCase().getBytes("UTF-8"))
}

private void handleWebhookPayload(Map payload) {
    String pushType = stringValue(payload.push_type) ?: "unknown"
    atomicState.webhookLastEventAt = now()
    atomicState.webhookLastEventType = pushType
    saveWebhookSample(pushType, payload)

    switch (pushType) {
        case "webhook_activation":
            setWebhookStatus(true, "Registered with Netatmo.")
            break
        case "webhook_deletion":
            setWebhookStatus(false, "Netatmo reports this webhook was removed. Click Done to register it again.")
            log.warn "Netatmo reports the webhook was removed; polling continues"
            break
        case "device_event":
            atomicState.webhookLastDeviceEventAt = now()
            scheduleWebhookRefresh()
            break
        default:
            debugLog "Netatmo webhook ${pushType} needs no action"
    }
}

// Netatmo may deliver bursts and repeats, so one read is scheduled at a time, soon after
// the first event but never closer to the previous read than the minimum spacing.
private void scheduleWebhookRefresh() {
    Long current = now()
    Long due = safeLong(atomicState.webhookRefreshDueAt)
    if (due != null && due > current) {
        return
    }

    Long lastFetch = safeLong(atomicState.lastStationFetchAt) ?: 0L
    Long at = Math.max(current + webhookFirstFetchDelayMs(), lastFetch + webhookMinFetchSpacingMs())
    atomicState.webhookRefreshDueAt = at
    runIn(((at - current) / 1000L) as Integer, "webhookRefresh")
}

void webhookRefresh() {
    atomicState.remove("webhookRefreshDueAt")
    pollSafely()
}

private Boolean webhooksCoverPolling() {
    if (settings.useWebhooks != true || atomicState.webhookRegistered != true) {
        return false
    }

    // Only device events prompt reads. Netatmo also sends webhook_activation when the
    // webhook is registered, and that says nothing about future readings.
    Long lastEvent = safeLong(atomicState.webhookLastDeviceEventAt)
    Long lastFetch = safeLong(atomicState.lastStationFetchAt)
    return lastEvent != null && lastFetch != null &&
        now() - lastEvent < webhookCoverageWindowMs() && now() - lastFetch < webhookCoverageWindowMs()
}

// The app page shows this so an event can be inspected and shared, so names, IDs and
// addresses are hidden. It's capped because it lives in app state.
// Read from appVersion(), not state, so it's right straight after a code update, before Done
String versionText() {
    return "<small>Netatmo Weather Station v${appVersion()}</small>"
}

private Integer webhookSampleLimit() { return 5 }

// The latest sample of each webhook type, newest first. Before 0.6.4 only one sample was
// kept (webhookLastPayload); it's carried over under the type its JSON names.
Map webhookSamples() {
    Map samples = atomicState.webhookSamples instanceof Map ? new LinkedHashMap((Map)atomicState.webhookSamples) : [:]
    Map legacy = atomicState.webhookLastPayload instanceof Map ? (Map)atomicState.webhookLastPayload : null
    if (legacy && samples.isEmpty()) {
        String type = "unknown"
        try {
            Object parsed = new groovy.json.JsonSlurper().parseText(legacy.json as String)
            type = parsed instanceof Map ? (stringValue(((Map)parsed).push_type) ?: "unknown") : "unknown"
        } catch (Exception ignored) {
        }
        samples[type] = [at: legacy.at, json: legacy.json]
    }
    return samples.sort { -(safeLong(((Map)it.value).at) ?: 0L) }
}

private void saveWebhookSample(String pushType, Map payload) {
    Map samples = webhookSamples()
    samples.remove(pushType)
    Map updated = [(pushType): [at: now(), json: webhookDiagnosticJson(payload)]]
    samples.each { k, v -> if (updated.size() < webhookSampleLimit()) { updated[k] = v } }
    atomicState.webhookSamples = updated
    atomicState.webhookLastPayload = null
}

String webhookSamplesHtml() {
    Map samples = webhookSamples()
    if (samples.isEmpty()) {
        return null
    }
    String items = samples.collect { type, sample ->
        "<b>${escapeHtml(type as String)}</b> (${escapeHtml(formatTimestamp(((Map)sample).at))}):<pre style=\"white-space:pre-wrap;word-break:break-all;\">${escapeHtml(((Map)sample).json as String)}</pre>"
    }.join("")
    return "<b>Latest webhook of each type</b>, with names and IDs hidden:<br>${items}"
}

private String webhookDiagnosticJson(Map payload) {
    String json = groovy.json.JsonOutput.toJson(hideWebhookIdentifiers(payload))
    return json.length() > 4000 ? json.substring(0, 4000) + " ...(cut off)" : json
}

private Object hideWebhookIdentifiers(Object value, String key = null) {
    List hiddenKeys = ["user_id", "home_id", "home_name", "device_id", "id", "room_id", "name", "module_name", "station_name",
        "bridge", "modules_bridged", "module_bridged", "coordinates", "place", "city", "street", "address"]
    if (key != null && key.toLowerCase() in hiddenKeys) {
        return "(hidden)"
    }
    if (value instanceof Map) {
        return ((Map)value).collectEntries { k, v -> [(k): hideWebhookIdentifiers(v, k as String)] }
    }
    if (value instanceof List) {
        return ((List)value).collect { hideWebhookIdentifiers(it) }
    }
    if (value instanceof String && value ==~ /(?i)([0-9a-f]{2}[:-]){5}[0-9a-f]{2}/) {
        return "(hidden)"
    }
    return value
}

private void schedulePolling() {
    String interval = pollIntervalSetting()
    if (interval == "Disabled") {
        state.remove("pollScheduledAt")
        state.remove("pollRescheduledAt")
        state.lastPollStatus = state.lastPollStatus ?: "Disabled"
        state.lastPollMessage = "Scheduled polling is disabled."
        debugLog "Netatmo scheduled polling disabled"
        return
    }

    try {
        switch (interval) {
            case "5":
                runEvery5Minutes("poll")
                break
            case "10":
                runEvery10Minutes("poll")
                break
            case "15":
                runEvery15Minutes("poll")
                break
            case "30":
                runEvery30Minutes("poll")
                break
            default:
                log.warn "Unsupported Netatmo poll interval ${interval}; scheduled polling disabled"
                state.remove("pollScheduledAt")
                state.remove("pollRescheduledAt")
                state.lastPollStatus = "Disabled"
                state.lastPollMessage = "Unsupported poll interval ${interval}."
                return
        }
        state.pollScheduledAt = now()
        if (!state.lastPollAt) {
            state.lastPollStatus = "Scheduled"
            state.lastPollMessage = "Waiting for first scheduled poll."
        }
        debugLog "Netatmo scheduled polling every ${interval} minute(s)"
    } catch (Exception e) {
        log.error "Failed to schedule Netatmo polling: ${exceptionSummary(e)}"
        debugLog "Netatmo polling schedule exception details: ${e}"
        state.remove("pollScheduledAt")
        state.remove("pollRescheduledAt")
        state.lastPollStatus = "Error"
        state.lastPollMessage = "Failed to schedule polling."
    }
}

private void reschedulePolling(String reason = null) {
    try {
        unschedule("poll")
    } catch (Exception e) {
        log.warn "Could not clear existing Netatmo poll schedule before rescheduling: ${exceptionSummary(e)}"
        debugLog "Netatmo unschedule poll exception details: ${e}"
    }

    schedulePolling()

    if (!pollingDisabled()) {
        state.pollRescheduledAt = now()
        state.lastPollStatus = "Scheduled"
        state.lastPollMessage = reason ?: "Polling schedule refreshed. Waiting for next scheduled run."
        log.info "Netatmo polling schedule refreshed${reason ? ': ' + reason : ''}"
    }
}

private void repairStalePollingIfNeeded() {
    if (pollingDisabled() || state.netatmoAuthenticated != true || !selectedDeviceDniList()) {
        return
    }

    Long staleSince = pollingStaleSince()
    if (!staleSince) {
        return
    }

    Long lastRepair = state.pollRescheduledAt instanceof Number ? (state.pollRescheduledAt as Long) : null
    Long threshold = pollStaleThresholdMs()
    if (lastRepair && (now() - lastRepair) < threshold) {
        return
    }

    reschedulePolling("Polling schedule was refreshed because the last expected poll appeared stale.")
}

private Boolean pollingDisabled() {
    return pollIntervalSetting() == "Disabled"
}

private Long pollingStaleSince() {
    Long threshold = pollStaleThresholdMs()
    if (threshold == null) {
        return null
    }

    Long lastPoll = state.lastPollAt instanceof Number ? (state.lastPollAt as Long) : null
    Long scheduledAt = state.pollScheduledAt instanceof Number ? (state.pollScheduledAt as Long) : null
    Long rescheduledAt = state.pollRescheduledAt instanceof Number ? (state.pollRescheduledAt as Long) : null
    Long reference = [lastPoll, scheduledAt, rescheduledAt].findAll { it != null }.max()
    if (!reference) {
        return now()
    }

    return (now() - reference) > threshold ? reference : null
}

private Long pollStaleThresholdMs() {
    Integer minutes = pollIntervalMinutesAsInteger()
    if (minutes == null) {
        return null
    }

    Integer thresholdMinutes = (minutes * 2) + 5
    return thresholdMinutes * 60L * 1000L
}

private Integer pollIntervalMinutesAsInteger() {
    String interval = pollIntervalSetting()
    if (interval == "Disabled") {
        return null
    }

    try {
        return interval as Integer
    } catch (Exception e) {
        debugLog "Could not parse Netatmo poll interval ${interval}: ${exceptionSummary(e)}"
        return null
    }
}

private Boolean ensureEndpointAccessToken() {
    if (state.hubitatEndpointAccessToken && state.accessToken != state.hubitatEndpointAccessToken) {
        state.accessToken = state.hubitatEndpointAccessToken
        debugLog "Restored Hubitat endpoint token state"
    }

    if (!state.hubitatEndpointAccessToken) {
        try {
            state.hubitatEndpointAccessToken = createAccessToken()
            state.accessToken = state.hubitatEndpointAccessToken
            debugLog "Created Hubitat endpoint access token"
        } catch (Exception e) {
            state.hubitatEndpointAccessToken = null
            log.warn "Hubitat app OAuth is not enabled yet; Netatmo authorization cannot start until it is enabled in Apps Code."
            debugLog "Hubitat endpoint token creation failed: ${exceptionSummary(e)}"
            return false
        }
    }
    return !!state.hubitatEndpointAccessToken
}

private String buildDni(String stationId, String moduleId) {
    return "netatmo:${stationId}:${moduleId}"
}

private String deviceClassForModuleType(String moduleType) {
    switch (moduleType) {
        case "NAMain":
            return "base"
        case "NAModule1":
            return "outdoor"
        case "NAModule4":
            return "indoor"
        case "NAModule3":
            return "rain"
        case "NAModule2":
            return "wind"
        default:
            return "unknown"
    }
}

private String displayNameForDevice(String stationName, String moduleName, String deviceClass) {
    if (deviceClass == "base") {
        return stationName ?: moduleName ?: "Netatmo Weather Base Station"
    }

    if (stationName && moduleName) {
        return "${stationName} - ${moduleName}"
    }

    return moduleName ?: stationName ?: "Netatmo ${deviceClass ?: 'unknown'}"
}

private Boolean reachableFromSource(Map source) {
    if (source.reachable != null) {
        return source.reachable == true || source.reachable == "true"
    }

    return true
}

private Long lastSeenFromSource(Map source) {
    return safeLong(source.last_seen)
}

private Long lastMessageFromSource(Map source) {
    return safeLong(source.last_message)
}

private String measurementTimeFromSource(Map source) {
    Map dashboard = source.dashboard_data instanceof Map ? (Map)source.dashboard_data : [:]
    return safeEpochSecondsAsString(dashboard.time_utc)
}

private List dataTypesFromSource(Map source) {
    if (!(source?.data_type instanceof List)) {
        return null
    }

    List values = ((List)source.data_type).collect { stringValue(it) }.findAll { it != null }
    return values ?: null
}

private Map placeFromSource(Map source) {
    return source?.place instanceof Map ? (Map)source.place : [:]
}

private String placeStringFromSource(Map source, String key) {
    return stringValue(placeFromSource(source)[key])
}

private BigDecimal placeNumberFromSource(Map source, String key) {
    return numberValue(placeFromSource(source)[key])
}

private String buildApiUrl(String path) {
    String normalizedPath = path ?: ""
    if (normalizedPath.startsWith("http://") || normalizedPath.startsWith("https://")) {
        return normalizedPath
    }
    if (!normalizedPath.startsWith("/")) {
        normalizedPath = "/${normalizedPath}"
    }
    return "${netatmoApiBaseUrl()}${normalizedPath}"
}

private Boolean successStatus(Object status) {
    Integer statusCode = safeInteger(status)
    return statusCode != null && statusCode >= 200 && statusCode < 300
}

private Integer responseStatusFromException(Exception e) {
    try {
        return safeInteger(e?.response?.status)
    } catch (Exception ignored) {
        return null
    }
}

private Map responseDataAsMap(Object data) {
    if (data instanceof Map) {
        return (Map)data
    }

    if (data instanceof String) {
        try {
            Object parsed = parseJson(data as String)
            if (parsed instanceof Map) {
                return (Map)parsed
            }
        } catch (Exception e) {
            log.warn "Could not parse Netatmo response JSON text: ${exceptionSummary(e)}"
            debugLog "Unexpected Netatmo JSON text: ${data}"
        }
    }

    log.warn "Netatmo response data was not a map"
    debugLog "Unexpected Netatmo response data: ${data}"
    return [:]
}

private String toQueryString(Map query) {
    return (query ?: [:]).collect { key, value ->
        "${urlEncode(key as String)}=${urlEncode(value == null ? "" : value as String)}"
    }.join("&")
}

private String urlEncode(String value) {
    return java.net.URLEncoder.encode(value ?: "", "UTF-8")
}

private Long safeLong(Object value) {
    try {
        return value == null ? null : value as Long
    } catch (Exception e) {
        debugLog "Could not convert value to Long: ${value}"
        return null
    }
}

private Integer safeInteger(Object value) {
    try {
        return value == null ? null : value as Integer
    } catch (Exception e) {
        debugLog "Could not convert value to Integer: ${value}"
        return null
    }
}

private BigDecimal numberValue(Object value) {
    try {
        return value == null ? null : value as BigDecimal
    } catch (Exception e) {
        debugLog "Could not convert value to number: ${value}"
        return null
    }
}

private String stringValue(Object value) {
    if (value == null) {
        return null
    }

    String text = value as String
    return text.trim() ? text : null
}

private String formatTimestamp(Object timestamp) {
    Long millis = safeLong(timestamp)
    if (!millis) {
        return "unknown"
    }
    return new Date(millis).format("yyyy-MM-dd HH:mm:ss z", location?.timeZone ?: TimeZone.getDefault())
}

private String safeEpochSecondsAsString(Object value) {
    Long seconds = safeLong(value)
    if (seconds == null) {
        return null
    }

    try {
        return new Date(seconds * 1000L).format("yyyy-MM-dd HH:mm:ss z", location?.timeZone ?: TimeZone.getDefault())
    } catch (Exception e) {
        log.warn "Could not format Netatmo epoch seconds value ${value}: ${exceptionSummary(e)}"
        return value as String
    }
}

private String exceptionSummary(Exception e) {
    String message = e?.message ?: e?.toString() ?: "Unknown exception"
    Integer status = responseStatusFromException(e)
    return status ? "HTTP ${status}: ${message}" : message
}

private Map safeCallbackParams(Map callbackParams) {
    return [
        code: callbackParams?.code ? "present" : "missing",
        state: callbackParams?.state ? "present" : "missing",
        error: callbackParams?.error
    ]
}

private String callbackRemediationText(String errorCode) {
    if (errorCode == "redirect_uri_mismatch") {
        return "Your Netatmo application has a Redirect URI saved that does not match this hub. " +
            "Sign in at https://dev.netatmo.com/apps/, open the application whose Client ID you entered in Hubitat, " +
            "clear the Redirect URI field, and save. Then return to Hubitat and click Authorize Netatmo again. " +
            "This integration does not need a Redirect URI. " +
            "If that same Netatmo application is already in use on another Hubitat hub, create a separate Netatmo application for this hub instead."
    }

    if (errorCode == "invalid_client") {
        return "Netatmo did not recognize the Client ID or Client Secret. Recopy both from your application at " +
            "https://dev.netatmo.com/apps/ and paste them into Hubitat again, making sure no extra spaces are included."
    }

    if (errorCode == "access_denied") {
        return "The authorization request was declined. Click Authorize Netatmo again and choose YES, I ACCEPT."
    }

    return ""
}

private renderCallbackPage(String title, String message, String remediation = "") {
    String remediationHtml = remediation ? "    <p><strong>How to fix this:</strong> ${escapeHtml(remediation)}</p>\n" : ""
    def html = """
<!DOCTYPE html>
<html>
<head>
  <title>${escapeHtml(title)}</title>
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <style>
    body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; margin: 32px; line-height: 1.45; color: #202124; }
    .panel { max-width: 640px; }
  </style>
</head>
<body>
  <main class="panel">
    <h2>${escapeHtml(title)}</h2>
    <p>${escapeHtml(message)}</p>
${remediationHtml}    <p>Close this tab, then return to the Netatmo Weather Station integration page in Hubitat and refresh it to see the latest authorization status.</p>
  </main>
</body>
</html>
"""
    return render(contentType: 'text/html', data: html)
}

private String escapeHtml(String value) {
    return (value ?: "")
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
}

private void debugLog(String message) {
    if (settings.debugLogging == true) {
        log.debug message
    }
}
