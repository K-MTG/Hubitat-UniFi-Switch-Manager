/**
 * UniFi Switch Port Manager
 *
 * Filename: unifi-switch-port.groovy
 * Version:  0.1.3
 *
 * Description:
 * - Represents a single port on a UniFi switch (e.g. a PoE port feeding a
 *   camera) as a Hubitat Switch
 * - on()  -> port forwards traffic normally, assigned to the configured
 *            network/VLAN
 * - off() -> port traffic is fully blocked; PoE stays on (device keeps
 *            power, just loses network connectivity - e.g. to stop a
 *            camera from recording without powering it off)
 * - Talks to the UniFi Network controller's private/internal API (the same
 *   one its own web UI uses), not the official read-only Integration API
 *   (see Notes)
 * - Cookie + CSRF session auth (POST /api/auth/login) for every command;
 *   the session is NOT cached in device state (see Notes)
 *
 * Notes:
 * - This driver targets UniFi OS controllers (UDM/UDM Pro/UDM SE/UCG-Max/
 *   Cloud Gateway, etc.) where API paths are prefixed with /proxy/network.
 *   A classic self-hosted controller or Cloud Key Gen1 would need that
 *   prefix removed and /api/login instead of /api/auth/login.
 * - Ubiquiti's official local "API key" feature (Settings > Control Plane
 *   > Integrations) only grants access to the read-only Integration API
 *   (/proxy/network/integration/v1/...) - confirmed live that PUT/PATCH
 *   on that API's /devices/{id} returns 405 Method Not Allowed. Writing
 *   port config requires a real local admin account and the private API
 *   the web UI itself uses, authenticated via session cookie + CSRF token.
 * - GET on /proxy/network/api/s/{site}/rest/device (or .../rest/device/
 *   {id}) 404s on the tested firmware. Reads go through
 *   /proxy/network/api/s/{site}/stat/device (returns the full device list
 *   including port_overrides; filter client-side by _id/mac). Writes go
 *   through PUT /proxy/network/api/s/{site}/rest/device/{id}, which
 *   replaces the entire port_overrides array - not a per-port patch - so
 *   this driver always fetches the current array and mutates only the one
 *   port entry before writing it back.
 * - There is no direct "disable this port" field. The `forward` field
 *   (all/native/customize/disabled) is server-derived and read-only -
 *   confirmed live that PUTting forward:"disabled" by itself is silently
 *   ignored and reverts to its previous value on the next read. The
 *   actual mechanism (reverse-engineered from the controller UI's own
 *   network-tab requests) is to clear the port's native network and lock
 *   out all tagged VLANs:
 *     off(): native_networkconf_id: "", tagged_vlan_mgmt: "block_all",
 *            port_security_enabled: true, port_security_mac_address: []
 *     on():  native_networkconf_id: <resolved id>, tagged_vlan_mgmt:
 *            "auto", port_security_enabled: false,
 *            port_security_mac_address: []
 *   poe_mode/port_poe are never touched by this driver - confirmed live
 *   that PoE delivery is unaffected by the above in both directions.
 * - The target network/VLAN is looked up by name (rest/networkconf) on
 *   every on(), rather than caching its Mongo _id, so a network being
 *   recreated/renumbered doesn't leave the driver pointing at a stale id.
 * - The session cookie/CSRF token are deliberately not cached in `state`
 *   for the same reason as the sibling UniFi Camera Manager driver:
 *   Hubitat's device state is shown in plaintext in the UI, unlike the
 *   masked `password` preference field, so caching a live session there
 *   would leave a working bearer credential sitting around in the clear.
 * - Failed commands are retried inline (pauseExecution), not via runIn.
 *   Every write replaces the switch's whole port_overrides array
 *   (read-modify-write), so a retry running in the background could
 *   interleave with another port device's command on the same switch and
 *   silently overwrite it. Retrying inline keeps a rule that toggles
 *   several ports in turn strictly sequential, at the cost of holding up
 *   the next device while this one retries. Re-running an attempt is safe
 *   even if a timed-out PUT actually landed: it re-reads and writes the
 *   same values.
 *
 * Changes (0.1.3):
 * - Pick the session cookie by name (TOKEN) from all Set-Cookie headers.
 *   Newer UniFi OS versions also send a blank LOCAL_UBIC_AUTH cookie on
 *   login, and sending that one instead gets a 401 on every later request
 * - testConnection now also reads the device list, so it no longer reports
 *   "online" when login works but the session is refused
 * - Debug logging lists the login cookies' names and lengths (never values)
 *
 * Changes (0.1.2):
 * - Retry transient failures (timeouts, connection errors, 5xx, a 401 on
 *   the write) up to twice more, 5s then 15s apart, with a fresh login
 *   each attempt. Permanent failures (bad credentials, switch/network not
 *   found, other 4xx) still fail immediately.
 * - A failed device-list fetch no longer also logs a misleading "Switch
 *   ... not found"
 *
 * Changes (0.1.1):
 * - Trim/lowercase MAC and network-name comparisons for whitespace safety
 * - Clarify the resp.data.data JSON access with an inline comment
 *
 * Changes (0.1.0):
 * - Initial Release
 */

import groovy.transform.Field

// Seconds to wait before each retry of a failed on()/off(); total attempts
// is RETRY_DELAYS_SEC.size() + 1. See file header Notes for why inline.
@Field static final List<Integer> RETRY_DELAYS_SEC = [5, 15]

// Name of the UniFi OS session cookie set by /api/auth/login
@Field static final String SESSION_COOKIE = "TOKEN"

@Field static final String RESULT_OK = "ok"
@Field static final String RESULT_RETRY = "retry"
@Field static final String RESULT_FAIL = "fail"

metadata {
    definition(
        name: "UniFi Switch Port Manager",
        namespace: "k-mtg",
        author: "K-MTG",
        importUrl: "https://raw.githubusercontent.com/K-MTG/hubitat-unifi-switch-manager/refs/heads/main/drivers/unifi-switch-port.groovy"
    ) {
        capability "Switch"
        capability "Actuator"

        command "testConnection"

        attribute "commStatus", "string"
    }

    preferences {
        input name: "controllerIp", type: "string", title: "UniFi Controller IP Address", required: true
        input name: "controllerUsername", type: "string", title: "Controller Local Admin Username", required: true
        input name: "controllerPassword", type: "password", title: "Controller Local Admin Password", required: true
        input name: "siteName", type: "string", title: "Site Name", defaultValue: "default", required: true
        input name: "switchMac", type: "string", title: "Switch MAC Address (e.g. aa:bb:cc:dd:ee:ff)", required: true
        input name: "portIdx", type: "number", title: "Port Number", required: true
        input name: "activeNetworkName", type: "string", title: "Network/VLAN Name To Assign When Active", defaultValue: "Default", required: true
        input name: "debugLogging", type: "bool", title: "Enable debug logging", defaultValue: false
    }
}

/* ================= Lifecycle ================= */

def installed() {
    logInfo "Installed"
    sendEvent(name: "switch", value: "on")
    sendEvent(name: "commStatus", value: "unknown")
}

def updated() {
    logInfo "Updated"

    unschedule("logsOff")
    if (debugLogging) {
        runIn(1800, "logsOff")
    }
}

private void logsOff() {
    logInfo "Debug logging auto-disabled"
    device.updateSetting("debugLogging", [value: "false", type: "bool"])
}

/* ================= Capability: Switch ================= */

def on() {
    logInfo "Activating port ${portIdx} (assigning to network '${activeNetworkName}')"

    if (applyPortState(true)) {
        sendEvent(name: "switch", value: "on")
        logInfo "Port ${portIdx} active"
    } else {
        logWarn "Activate failed; leaving switch state unchanged"
    }
}

def off() {
    logInfo "Disabling port ${portIdx} (traffic blocked, PoE left on)"

    if (applyPortState(false)) {
        sendEvent(name: "switch", value: "off")
        logInfo "Port ${portIdx} disabled"
    } else {
        logWarn "Disable failed; leaving switch state unchanged"
    }
}

/* ================= Diagnostics ================= */

/**
 * Read-only: logs in and looks up the configured switch, which is the same
 * path on()/off() take before writing. Never changes the port.
 */
def testConnection() {
    logInfo "Testing connection / credentials"

    Map session = null
    Map switchDevice = null
    boolean listFetched = false
    try {
        session = login()
        if (session) {
            switchDevice = findSwitchDevice(session)
            listFetched = true
        }
    } catch (Exception ignored) {
        // already logged by login() / findSwitchDevice()
    }

    sendEvent(name: "commStatus", value: switchDevice ? "online" : "offline")
    if (switchDevice) {
        logInfo "Connection OK"
    } else if (listFetched) {
        logWarn "Logged in, but switch with MAC ${switchMac} not found on site '${siteName}'"
    } else if (session) {
        logWarn "Logged in, but the device list could not be read - check the account's Network access and the site name"
    } else {
        logWarn "Connection failed - check controller IP/username/password"
    }
}

/* ================= Controller API ================= */

/**
 * Runs attemptPortState(), retrying transient failures after each delay in
 * RETRY_DELAYS_SEC. Retries are inline - see file header Notes.
 */
private boolean applyPortState(boolean active) {
    int maxAttempts = RETRY_DELAYS_SEC.size() + 1
    for (int attempt = 1; attempt <= maxAttempts; attempt++) {
        String result = attemptPortState(active)
        if (result == RESULT_OK) return true
        if (result == RESULT_FAIL) return false

        if (attempt < maxAttempts) {
            int delaySec = RETRY_DELAYS_SEC[attempt - 1]
            logWarn "Attempt ${attempt}/${maxAttempts} failed; retrying in ${delaySec}s"
            pauseExecution(delaySec * 1000L)
        }
    }
    logWarn "Giving up after ${maxAttempts} attempts"
    return false
}

/**
 * One attempt: logs in, finds the target switch + (for on()) resolves the
 * target network's id, mutates only this port's override entry, and PUTs
 * the full port_overrides array back. Returns RESULT_OK, RESULT_RETRY
 * (transient - worth another attempt with a fresh login) or RESULT_FAIL.
 */
private String attemptPortState(boolean active) {
    Map session
    Map switchDevice
    String targetNetworkId = ""
    try {
        session = login()
        if (!session) return RESULT_FAIL

        switchDevice = findSwitchDevice(session)
        if (!switchDevice) {
            logWarn "Switch with MAC ${switchMac} not found on site '${siteName}'"
            return RESULT_FAIL
        }

        if (active) {
            targetNetworkId = findNetworkIdByName(session, activeNetworkName)
            if (targetNetworkId == null) {
                logWarn "Network '${activeNetworkName}' not found on site '${siteName}'"
                return RESULT_FAIL
            }
        }
    } catch (Exception e) {
        // The helper that threw has already logged what failed
        return isTransient(e) ? RESULT_RETRY : RESULT_FAIL
    }

    List overrides = (switchDevice.port_overrides ?: []).collect { new LinkedHashMap(it) }
    Integer targetIdx = portIdx as Integer
    Map portOverride = overrides.find { (it.port_idx as Integer) == targetIdx }
    if (!portOverride) {
        portOverride = [port_idx: targetIdx, poe_mode: "auto"]
        overrides << portOverride
    }

    if (active) {
        portOverride.native_networkconf_id = targetNetworkId
        portOverride.tagged_vlan_mgmt = "auto"
        portOverride.port_security_enabled = false
        portOverride.port_security_mac_address = []
    } else {
        portOverride.native_networkconf_id = ""
        portOverride.tagged_vlan_mgmt = "block_all"
        portOverride.port_security_enabled = true
        portOverride.port_security_mac_address = []
    }

    Integer status = putPortOverrides(switchDevice._id as String, overrides, session)
    if (status != null && status < 300) return RESULT_OK

    logWarn "PUT port_overrides failed (status=${status})"
    // null = no HTTP response (timeout/connection error); 401 = session
    // rejected, and the next attempt logs in fresh
    return (status == null || status == 401 || status >= 500) ? RESULT_RETRY : RESULT_FAIL
}

/**
 * Timeouts, connection errors and 5xx responses are worth retrying. Any
 * other HTTP error (e.g. a 401 from a bad login) won't fix itself, and
 * repeating a bad login can trip the controller's login rate limiting.
 */
private boolean isTransient(Exception e) {
    if (e instanceof groovyx.net.http.HttpResponseException) {
        Integer status = e.response?.status
        return status == null || status >= 500
    }
    return true
}

/**
 * stat/device returns the full device list (GET on rest/device 404s on
 * this firmware - see file header Notes). Filtered client-side by MAC.
 * Returns null if the switch isn't in the list; throws if the fetch fails.
 */
private Map findSwitchDevice(Map session) {
    Map params = [
        uri            : "https://${controllerIp}",
        path           : "/proxy/network/api/s/${siteName}/stat/device",
        headers        : ["Cookie": session.cookie, "X-Csrf-Token": session.csrf],
        contentType    : "application/json",
        ignoreSSLIssues: true,
        timeout        : 15
    ]

    String macLower = switchMac?.trim()?.toLowerCase()
    Map found = null
    try {
        httpGet(params) { resp ->
            // resp.data is Hubitat's parsed JSON body; UniFi's own response
            // envelope is {"meta":..., "data":[...]}, hence resp.data.data
            found = resp.data?.data?.find { (it.mac as String)?.toLowerCase() == macLower }
        }
    } catch (Exception e) {
        logWarn "Failed to fetch device list: ${e.message}"
        throw e
    }
    return found
}

/**
 * Returns the network's _id, or null if no network has that name; throws
 * if the fetch fails.
 */
private String findNetworkIdByName(Map session, String name) {
    Map params = [
        uri            : "https://${controllerIp}",
        path           : "/proxy/network/api/s/${siteName}/rest/networkconf",
        headers        : ["Cookie": session.cookie, "X-Csrf-Token": session.csrf],
        contentType    : "application/json",
        ignoreSSLIssues: true,
        timeout        : 15
    ]

    String nameTrimmed = name?.trim()
    String id = null
    try {
        httpGet(params) { resp ->
            // resp.data is Hubitat's parsed JSON body; UniFi's own response
            // envelope is {"meta":..., "data":[...]}, hence resp.data.data
            def match = resp.data?.data?.find { it.name == nameTrimmed }
            id = match?._id
        }
    } catch (Exception e) {
        logWarn "Failed to fetch network list: ${e.message}"
        throw e
    }
    return id
}

private Integer putPortOverrides(String deviceId, List overrides, Map session) {
    Map params = [
        uri               : "https://${controllerIp}",
        path              : "/proxy/network/api/s/${siteName}/rest/device/${deviceId}",
        headers           : ["Cookie": session.cookie, "X-Csrf-Token": session.csrf],
        body              : [port_overrides: overrides],
        requestContentType: "application/json",
        contentType       : "application/json",
        ignoreSSLIssues   : true,
        timeout           : 15
    ]

    Integer status = null
    try {
        httpPut(params) { resp ->
            status = resp.status
            logDebug "PUT device/${deviceId} -> ${status}"
        }
    } catch (groovyx.net.http.HttpResponseException e) {
        status = e.response?.status
        logDebug "PUT device/${deviceId} -> ${status} (exception)"
    } catch (Exception e) {
        logWarn "PUT device/${deviceId} error: ${e.message}"
    }
    return status
}

/* ================= HTTP / Auth ================= */

/**
 * Logs in and returns [cookie, csrf]. Returns null if not configured or
 * the controller answered without a usable session; throws if the request
 * itself fails, so callers can tell a timeout from bad credentials.
 * Deliberately not cached in `state` - see file header Notes. The CSRF
 * token is returned directly as an X-Csrf-Token response header on UniFi
 * OS controllers - no JWT cookie decoding needed.
 *
 * The response can carry several Set-Cookie headers, including blank ones
 * that only clear an old cookie, so walk them all and pick SESSION_COOKIE
 * by name rather than relying on resp.headers.'Set-Cookie', which yields
 * just one of them.
 */
private Map login() {
    if (!controllerIp || !controllerUsername || !controllerPassword) {
        logWarn "Cannot login: controller IP/username/password not configured"
        return null
    }

    Map params = [
        uri               : "https://${controllerIp}",
        path              : "/api/auth/login",
        body              : [username: controllerUsername, password: controllerPassword],
        requestContentType: "application/json",
        contentType       : "application/json",
        ignoreSSLIssues   : true,
        timeout           : 15
    ]

    String token = null
    String csrf = null
    List<String> cookiesSeen = []
    try {
        httpPost(params) { resp ->
            resp.headers.each { header ->
                if ("Set-Cookie".equalsIgnoreCase(header.name as String)) {
                    // "NAME=value; path=/; ..." - the value may itself contain '='
                    String pair = (header.value as String).split(';')[0]
                    String name = pair.split('=', 2)[0].trim()
                    String value = pair.contains('=') ? pair.split('=', 2)[1].trim() : ""
                    cookiesSeen << "${name} (${value.length()} chars)".toString()
                    if (name == SESSION_COOKIE && value) token = value
                }
            }
            csrf = resp.headers?.'X-Csrf-Token'
        }
    } catch (Exception e) {
        logWarn "Login failed: ${e.message}"
        throw e
    }

    logDebug "Login cookies, in order: ${cookiesSeen}"
    if (!token || !csrf) {
        String missing = [token ? null : "${SESSION_COOKIE} cookie", csrf ? null : "CSRF token"].findAll().join(" and ")
        logWarn "Login response missing ${missing} (cookies received: ${cookiesSeen ?: 'none'})"
        return null
    }

    logDebug "Login OK"
    return [cookie: "${SESSION_COOKIE}=${token}".toString(), csrf: csrf]
}

/* ================= Logging ================= */

private logDebug(msg) { if (debugLogging) log.debug "${device.displayName}: ${msg}" }
private logInfo(msg)  { log.info  "${device.displayName}: ${msg}" }
private logWarn(msg)  { log.warn  "${device.displayName}: ${msg}" }
