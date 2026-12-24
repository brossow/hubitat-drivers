// Off-hub tests for the Holmes Wemo Heater driver. Run with tests/run.sh.
//
// The driver file is parsed (never run, so metadata{} and preferences{} are skipped) on
// top of HubStub, a minimal stand-in for the Hubitat sandbox. SOAP requests are queued and
// the tests answer them the way a real heater does; events arrive through parse().
//
// The answers follow what a real HRH7404 sent back. Addresses are documentation-only
// (192.0.2.x) and the MAC is made up.

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.codehaus.groovy.control.CompilerConfiguration

def gcl = new GroovyClassLoader(this.class.classLoader)
gcl.parseClass('''
package hubitat.device
class HubAction {
  Map params; String dni; Map options
  HubAction(Map p, String d = null, Map o = null) { params = p; dni = d; options = o }
}''')
gcl.parseClass('''
class FakeResponse {
  int status
  String data
  String error
  boolean hasError() { status < 200 || status >= 300 }
  String getErrorMessage() { hasError() ? (error ?: "status code: ${status}") : null }
}
class FakeHubResponse { String description }
abstract class HubStub extends Script {
  Map settingsMap = [:]
  Map state = [:]
  Map attrs = [:]
  Map data = [:]
  List events = []
  List logs = []
  List pending = []      // [handler, params, data] waiting for an answer
  List hubCommands = []
  Map scheduled = [:]    // handler name -> seconds, or the cron string
  long clock = 1767225600000L   // 2026-01-01T00:00:00Z
  def log = [error: { m -> logs << "error: $m" }, warn: { m -> logs << "warn: $m" },
             info: { m -> logs << "info: $m" }, debug: { m -> }]
  Map location = [hub: [localIP: "192.0.2.2"], temperatureScale: "F"]
  def device = null
  Map getSettings() { settingsMap }
  def propertyMissing(String n) { settingsMap[n] }
  long now() { clock }
  void advance(long ms) { clock += ms }
  void sendEvent(Map m) { events << m; attrs[m.name] = m.value }
  void asynchttpPost(String h, Map p, Map d = null) { pending << [h, p, d] }
  void sendHubCommand(def a) { hubCommands << a }
  void runIn(Number s, String h, Map o = null) { scheduled[h] = s }
  void pauseExecution(Number ms) { clock += ms as long }
  void runEvery1Minute(String h) { scheduled[h] = "every minute" }
  void runEvery5Minutes(String h) { scheduled[h] = "every 5 minutes" }
  void runEvery10Minutes(String h) { scheduled[h] = "every 10 minutes" }
  void runEvery15Minutes(String h) { scheduled[h] = "every 15 minutes" }
  void runEvery30Minutes(String h) { scheduled[h] = "every 30 minutes" }
  void schedule(String cron, String h) { throw new IllegalStateException("schedule() clashes with setSchedule on the hub") }
  void unschedule(String h = null) { if (h == null) scheduled.clear() else scheduled.remove(h) }
  Map parseLanMessage(String s) { new groovy.json.JsonSlurper().parseText(s) }
  void setup() {
    def self = this
    device = [displayName: "Heater", deviceNetworkId: "temp-dni",
              setDeviceNetworkId: { String v -> self.device.deviceNetworkId = v },
              currentValue: { String a -> self.attrs[a] },
              getDataValue: { String k -> self.data[k] },
              updateDataValue: { String k, String v -> self.data[k] = v },
              updateSetting: { String n, Map v -> self.settingsMap[n] = v.value }]
  }
}''')
def shell = new GroovyShell(gcl, new Binding(), new CompilerConfiguration(scriptBaseClass: 'HubStub'))
def driverFile = new File(args[0])
def manifest = new JsonSlurper().parse(new File(args[1]))
String filter = args.length > 2 ? args[2] : ""

def fresh = { Map settings = [:] ->
  def d = shell.parse(driverFile)
  d.setup()
  d.settingsMap.putAll([ipAddress: "192.0.2.37", onMode: "last", pollMinutes: "5", useEvents: true, txtEnable: true] + settings)
  d
}
// For a failure (status 408, as the hub reports a timeout or closed port) the body is the error text
def resp = { int status, String body = "" -> gcl.loadClass("FakeResponse").newInstance(status: status, data: body, error: status == 408 ? body : null) }

// What the heater sends back, escaped once inside the SOAP body as it really is
def esc = { String s -> s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") }
def envelope = { String action, String inner ->
  """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>
<u:${action}Response xmlns:u="urn:Belkin:service:deviceevent:1">
${inner}
</u:${action}Response>
</s:Body> </s:Envelope>"""
}
def attrList = { Map a -> "<attributeList>" + esc(a.collect { k, v -> "<attribute><name>${k}</name><value>${v}</value></attribute>" }.join("")) + "</attributeList>" }
Map base = [Mode: 2, Temperature: "63.0", SetTemperature: "70.0", AutoOffTime: 0, RunMode: 0, TimeRemaining: 0, WemoDisabled: 0, TempUnit: 1]
def heaterState = { Map more = [:] -> envelope("GetAttributes", attrList(base + more)) }
def setOk = envelope("SetAttributes", "<attributeList>0</attributeList>")
def info = envelope("GetInformation", "<Information>" + esc("<Device><DeviceInformation><firmwareVersion>WeMo_WW_2.00.0000.PVT-OWRT-Smart</firmwareVersion><macAddress>0200005E0001</macAddress><FriendlyName>Test Heater</FriendlyName><brandName>Holmes</brandName><productName>HeaterA</productName></DeviceInformation></Device>") + "</Information>")
// Stored schedules, as the heater sends them (the first is what the Wemo app left on a real one)
def rule = { Map r -> "<rule><id>${r.id}</id><name>${r.name}</name><template>do</template><min_version>1</min_version><max_version>2</max_version><enabled>${r.enabled != false}</enabled><parameters><when-days>${r.days ?: 'monday,tuesday,wednesday,thursday,friday,saturday,sunday'}</when-days><when-time>${r.from != null ? r.from : 77400}</when-time><when-duration>${r.secs ?: 34200}</when-duration><action-start><![CDATA[attribute.Mode='${r.mode ?: 'High'}' attribute.SetTemperature=${r.temp ?: 66} ]]></action-start><action-done><![CDATA[attribute.Mode='FrostProtect' attribute.SetTemperature=40 ]]></action-done></parameters></rule>".toString() }
def rulesReply = { List rs = [] -> envelope("GetRules", "<ruleList>" + esc('<rules xmlns="http://www.belkin.com/2014/wemo/rulestng">' + rs.collect { rule(it) }.join("") + "</rules>") + "</ruleList>") }
Map leftover = [id: "heat", name: "Heat"]
def signal = envelope("GetSignalStrength", "<SignalStrength>47</SignalStrength>")

// Answer the oldest queued request
def answer = { d, int status, String body = "" ->
  def (h, p, data) = d.pending.remove(0)
  d."$h"(resp(status, body), data)
  [p, data]
}
// Answer every queued request with whatever fits it, the way a healthy heater would
def answerAll = { d, Map more = [:] ->
  int guard = 0
  while (d.pending && guard++ < 50) {
    String a = d.pending[0][2].action
    answer(d, 200, a == "GetAttributes" ? heaterState(more) : a == "GetInformation" ? info : a == "GetSignalStrength" ? signal : a == "GetRules" ? rulesReply() : setOk)
  }
}
// The heater doesn't answer, nor the driver's one retry of the same request
def noAnswer = { d, String err = "Read timed out" ->
  def r = answer(d, 408, err)
  int i = d.pending.findIndexOf { it[2].retried && it[2].action == r[1].action }
  if (!r[1].retried && i >= 0) { def x = d.pending.remove(i); d."${x[0]}"(resp(408, err), x[2]) }
  r
}
def actions = { d -> d.pending.collect { it[2].action } }
def steps = { d -> d.pending.findAll { it[2].action == "SetAttributes" }.collect { it[2].step } }
// Answers SetAttributes one at a time and collects the steps in the order they were sent
def drainSets = { d ->
  List sent = []
  int guard = 0
  while (d.pending && guard++ < 50) {
    def (p, data) = answer(d, 200, d.pending[0][2].action == "SetAttributes" ? setOk : heaterState())
    if (data.step) sent << data.step
  }
  sent
}
def named = { d, String n -> d.events.findAll { it.name == n }*.value }
def ready = { Map settings = [:], Map more = [:] -> def d = fresh(settings); d.poll(); answerAll(d, more); d.events.clear(); d }

int failures = 0, ran = 0
def test = { String name, Closure body ->
  if (!name.toLowerCase().contains(filter.toLowerCase())) return
  ran++
  boolean ok; String detail = ""
  try { def r = body(); ok = r[0]; detail = r[1].toString() }
  catch (Throwable e) { ok = false; detail = "threw ${e.class.simpleName}: ${e.message}" }
  if (!ok) failures++
  println "${ok ? 'PASS' : 'FAIL'}  $name${!ok && detail ? '  ' + detail : ''}"
}

// ── Reading the heater ────────────────────────────────────────────────────

test("parse: attributes come out of a singly or doubly escaped list") {
  def d = fresh()
  Map once = d.attributesFrom(heaterState())
  Map twice = d.attributesFrom(esc(heaterState()))
  [once.Mode == "2" && once.SetTemperature == "70.0" && once == twice && once.size() == 8, [once, twice]]
}

test("poll: a GetAttributes answer fills in every attribute") {
  def d = fresh(); d.poll(); answerAll(d)
  Map want = [heaterMode: "high", thermostatMode: "heat", switch: "on", temperature: 63.0, heatingSetpoint: 70,
              thermostatSetpoint: 70, timeRemaining: 0, heaterTimer: 0, runMode: "off", thermostatOperatingState: "heating", healthStatus: "online", signalStrength: 47]
  Map got = want.collectEntries { k, v -> [k, d.attrs[k]] }
  [got.toString() == want.toString(), got]
}

test("poll: the request is the deviceevent GetAttributes SOAP call") {
  def d = fresh(); d.poll()
  Map p = d.pending[0][1]
  [p.uri == "http://192.0.2.37:49153" && p.path == "/upnp/control/deviceevent1" &&
   p.headers.SOAPACTION == '"urn:Belkin:service:deviceevent:1#GetAttributes"' && p.body.contains("<u:GetAttributes "), p]
}

test("poll: the same state again sends no events") {
  def d = ready(); d.poll(); answerAll(d)
  [d.events.isEmpty(), d.events]
}

test("poll: off reads as switch off, thermostat off, idle") {
  def d = ready(); d.poll(); answerAll(d, [Mode: 0])
  [d.attrs.switch == "off" && d.attrs.thermostatMode == "off" && d.attrs.heaterMode == "off" && d.attrs.thermostatOperatingState == "idle", d.attrs]
}

test("poll: room at or above the setpoint is idle") {
  def d = ready(); d.poll(); answerAll(d, [Temperature: "71.0"])
  [d.attrs.thermostatOperatingState == "idle", d.attrs]
}

test("poll: every mode code maps to its name") {
  def d = ready(); List got = []
  [0, 1, 2, 3, 4].each { m -> d.poll(); answerAll(d, [Mode: m]); got << d.attrs.heaterMode }
  [got == ["off", "frostProtect", "high", "low", "ecoSmart"], got]
}

test("poll: timer minutes become timeRemaining") {
  def d = ready(); d.poll(); answerAll(d, [TimeRemaining: 59, AutoOffTime: 59])
  [d.attrs.timeRemaining == 59, d.attrs]
}

test("heaterTimer: shows the heater's own timer apart from the driver's, and back to 0") {
  def d = ready(); d.setAutoOffTimer(30); drainSets(d)
  d.poll(); answerAll(d, [TimeRemaining: 119, AutoOffTime: 120])
  def set = [d.attrs.heaterTimer, d.attrs.timeRemaining]
  boolean warned = d.logs.any { it.contains("ignores remote requests to cancel it") }
  d.poll(); answerAll(d, [TimeRemaining: 0, AutoOffTime: 0])
  [set == [119, 30] && warned && d.attrs.heaterTimer == 0, [set, d.attrs.heaterTimer, d.logs]]
}

test("initialize: the network ID is the IP address in hex (the reported MAC is one off from the real one)") {
  def d = fresh(); d.initialize()
  [d.device.deviceNetworkId == "C0000225", d.device.deviceNetworkId]
}

test("refresh: GetInformation saves device data, including the reported MAC, but leaves the network ID alone") {
  def d = fresh(); d.initialize(); d.pending.clear(); d.refresh(); answerAll(d)
  [d.device.deviceNetworkId == "C0000225" && d.data.reportedMac == "0200005E0001" && d.data.model == "HeaterA" && d.data.brand == "Holmes" && d.data.wemoName == "Test Heater", [d.device.deviceNetworkId, d.data]]
}

test("refresh: one request each, no duplicate signal reading") {
  def d = fresh(); d.refresh()
  [actions(d).sort() == ["GetAttributes", "GetInformation", "GetRules", "GetSignalStrength"], actions(d)]
}

// ── Commands ──────────────────────────────────────────────────────────────

test("off: by default goes to Frost Protect, so the heater stays on Wi-Fi") {
  def d = ready(); d.off()
  [drainSets(d) == [[Mode: 1]], d.logs]
}

test("off: Really off chosen but not confirmed still goes to Frost Protect") {
  def d = ready([offAction: "off", offConfirmed: false]); d.off(); List a = drainSets(d)
  d.setHeaterMode("off"); List b = drainSets(d)
  [a == [[Mode: 1]] && b == [[Mode: 1]], [a, b]]
}

test("commands: Set Heater Mode doesn't offer off; Off is the only way") {
  String src = driverFile.text
  String line = src.readLines().find { it.contains('command "setHeaterMode"') }
  [line != null && !line.contains('"off"') && line.contains('"frostProtect"'), line]
}

test("off: Really off chosen and confirmed sends Mode 0, with a warning") {
  def d = ready([offAction: "off", offConfirmed: true]); d.off()
  [drainSets(d) == [[Mode: 0]] && d.logs.any { it.startsWith("warn") && it.contains("power button") }, d.logs]
}

test("off: Frost Protect reads as switch off and thermostat off by default") {
  def d = ready(); d.poll(); answerAll(d, [Mode: 1, SetTemperature: "40.0"])
  [d.attrs.switch == "off" && d.attrs.thermostatMode == "off" && d.attrs.heaterMode == "frostProtect", d.attrs]
}

test("off: with Really off confirmed, Frost Protect reads as on") {
  def d = ready([offAction: "off", offConfirmed: true]); d.poll(); answerAll(d, [Mode: 1, SetTemperature: "40.0"])
  [d.attrs.switch == "on" && d.attrs.thermostatMode == "heat", d.attrs]
}

test("on: from Frost Protect goes to the heating mode with the old setpoint") {
  def d = ready(); d.off(); drainSets(d); d.poll(); answerAll(d, [Mode: 1, SetTemperature: "40.0"])
  d.on()
  [drainSets(d) == [[Mode: 2], [SetTemperature: 70]], d.state]
}

test("preferences: going back to Frost Protect withdraws the confirmation") {
  def d = ready([offAction: "frostProtect", offConfirmed: true]); d.updated()
  [d.settingsMap.offConfirmed == "false", d.settingsMap]
}

test("preferences: Really off without the confirmation warns on save") {
  def d = ready([offAction: "off", offConfirmed: false]); d.updated()
  [d.logs.any { it.startsWith("warn") && it.contains("still uses Frost Protect") }, d.logs]
}

test("on: goes back to the last heating mode") {
  def d = ready([:], [Mode: 3]); d.off(); drainSets(d); d.poll(); answerAll(d, [Mode: 0])
  d.on()
  [drainSets(d) == [[Mode: 3]], d.state]
}

test("on: a fixed heating mode in Preferences wins") {
  def d = ready([onMode: "ecoSmart"], [Mode: 3]); d.on()
  [drainSets(d) == [[Mode: 4]], d.logs]
}

test("on: with nothing remembered, High") {
  def d = fresh(); d.on()
  [drainSets(d) == [[Mode: 2]], d.logs]
}

test("setThermostatMode: heat and off work; cool is refused without a request") {
  def d = ready(); d.setThermostatMode("cool")
  boolean none = d.pending.isEmpty() && d.logs.any { it.contains("'cool'") }
  d.setThermostatMode("off")
  [none && drainSets(d) == [[Mode: 1]], d.logs]
}

test("setHeaterMode: an unknown name is refused") {
  def d = ready(); d.setHeaterMode("turbo")
  [d.pending.isEmpty() && d.logs.any { it.startsWith("warn") }, d.logs]
}

test("setHeatingSetpoint: whole degrees, clamped to 60–85 °F with a warning") {
  def d = ready(); d.setHeatingSetpoint(70.4); List a = drainSets(d)
  d.setHeatingSetpoint(95); List b = drainSets(d)
  d.setHeatingSetpoint(30); List c = drainSets(d)
  [a == [[SetTemperature: 70]] && b == [[SetTemperature: 85]] && c == [[SetTemperature: 60]] && d.logs.count { it.startsWith("warn") } == 2 && d.logs.any { it.contains("use Off (Frost Protect holds 40") }, [a, b, c, d.logs]]
}

test("setAttributes: the attribute list is escaped once inside the SOAP body") {
  def d = ready(); d.setHeatingSetpoint(72)
  String body = d.pending[0][1].body
  [body.contains("<attributeList>&lt;attribute&gt;&lt;name&gt;SetTemperature&lt;/name&gt;&lt;value&gt;72&lt;/value&gt;&lt;/attribute&gt;</attributeList>") &&
   d.pending[0][1].headers.SOAPACTION == '"urn:Belkin:service:deviceevent:1#SetAttributes"', body]
}

test("setAttributes: steps go one at a time, each after the last is answered") {
  def d = ready(); d.setHeaterMode("low"); d.setHeatingSetpoint(66)   // the setpoint while the mode is still out
  int out = d.pending.count { it[2].action == "SetAttributes" }
  [out == 1 && drainSets(d) == [[Mode: 3], [SetTemperature: 66]], [out, d.pending]]
}

test("setAttributes: a step the heater refuses drops the rest, warns, and isn't retried") {
  def d = ready([port: 49153]); d.setHeaterMode("low"); d.setHeatingSetpoint(66)
  answer(d, 500)
  [d.pending.isEmpty() && d.state.queue == [] && !d.state.missed && d.logs.any { it.contains("refused") }, [d.pending, d.logs, d.state.missed]]
}

test("setAttributes: a fresh read follows the last step") {
  def d = ready(); d.off(); answer(d, 200, setOk)
  [d.scheduled.poll == 2, d.scheduled]
}

// ── Frost Protect ─────────────────────────────────────────────────────────

test("frost: leaving Frost Protect puts the previous setpoint back, after the mode") {
  def d = ready()                                     // High at 70
  d.setHeaterMode("frostProtect"); drainSets(d)
  d.poll(); answerAll(d, [Mode: 1, SetTemperature: "40.0"])
  d.setHeaterMode("high")
  [drainSets(d) == [[Mode: 2], [SetTemperature: 70]], d.state]
}

test("frost: the heater's 40 °F after leaving Frost Protect isn't taken as the new setpoint") {
  def d = ready()
  d.poll(); answerAll(d, [Mode: 1, SetTemperature: "40.0"])
  d.poll(); answerAll(d, [Mode: 2, SetTemperature: "40.0"])   // someone pressed High on the heater
  [d.state.comfortF == 70, d.state]
}

test("frost: a setpoint set during Frost Protect is kept for later, not sent") {
  def d = ready(); d.poll(); answerAll(d, [Mode: 1, SetTemperature: "40.0"])
  d.setHeatingSetpoint(68)
  boolean none = d.pending.isEmpty()
  d.setHeaterMode("low")
  [none && drainSets(d) == [[Mode: 3], [SetTemperature: 68]], d.state]
}

// ── Timer (runs on the hub; the heater's own timer would end in a real off) ─

test("timer: runs on the hub and never writes the heater's own timer") {
  def d = ready(); d.setAutoOffTimer(45)
  [d.pending.isEmpty() && d.scheduled.timerDone == 2700 && d.scheduled.timerTick == "every minute" && d.attrs.timeRemaining == 45, [d.pending, d.scheduled, d.attrs]]
}

test("timer: counts down each minute") {
  def d = ready(); d.setAutoOffTimer(45)
  d.advance(10 * 60000L); d.timerTick()
  [d.attrs.timeRemaining == 35, d.attrs.timeRemaining]
}

test("timer: when it ends, it does what Off does (Frost Protect by default)") {
  def d = ready(); d.setAutoOffTimer(1); d.advance(60000L); d.timerDone()
  [drainSets(d) == [[Mode: 1]] && d.attrs.timeRemaining == 0 && d.state.timerEndsAt == null && !d.scheduled.timerTick, [d.state, d.scheduled]]
}

test("timer: turns the heater on first when it's off or in Frost Protect") {
  def d = ready(); d.poll(); answerAll(d, [Mode: 1, SetTemperature: "40.0"])
  d.setAutoOffTimer(30)
  [drainSets(d) == [[Mode: 2], [SetTemperature: 70]], d.state]
}

test("timer: out-of-range minutes are refused") {
  def d = ready(); d.setAutoOffTimer(0); d.setAutoOffTimer(2000)
  [d.pending.isEmpty() && !d.state.timerEndsAt && d.logs.count { it.startsWith("warn") } == 2, d.logs]
}

test("timer: cancel stops it without touching the heater") {
  def d = ready(); d.setAutoOffTimer(30); d.cancelAutoOffTimer()
  [d.pending.isEmpty() && d.state.timerEndsAt == null && d.attrs.timeRemaining == 0 && !d.scheduled.timerDone, [d.state, d.scheduled]]
}

test("timer: a timer set on the heater itself is shown, warned about once, and not cancelled remotely") {
  def d = ready()
  d.poll(); answerAll(d, [TimeRemaining: 20]); d.poll(); answerAll(d, [TimeRemaining: 19])
  int warns = d.logs.count { it.startsWith("warn") && it.contains("set on the heater itself") }
  int shown = d.attrs.timeRemaining
  d.cancelAutoOffTimer()
  [warns == 1 && shown == 19 && d.pending.isEmpty() && d.logs.any { it.contains("cancel it with the heater's own buttons") }, d.logs]
}

test("timer: timeRemaining shows whichever ends first") {
  def d = ready(); d.setAutoOffTimer(30); d.poll(); answerAll(d, [TimeRemaining: 12])
  [d.attrs.timeRemaining == 12, d.attrs.timeRemaining]
}

test("timer: survives Save Preferences, and one that ended meanwhile finishes") {
  def d = ready(); d.setAutoOffTimer(30); d.advance(10 * 60000L); d.updated(); d.pending.clear()
  def again = d.scheduled.timerDone
  d.advance(30 * 60000L); d.initialize()
  [again == 1200 && d.pending.any { it[2].step == [Mode: 1] } && d.state.timerEndsAt == null, [again, d.pending*.get(2)]]
}

// ── Missed commands and restarts ───────────────────────────────────────────

def outage = { d -> 2.times { d.poll(); noAnswer(d); d.pending.clear() } }
def failSet = { d -> while (d.pending) { def a = d.pending[0][2].action; noAnswer(d); if (a != "SetAttributes") break } ; d.pending.clear() }

test("catch-up: a heat command missed while unreachable is applied when it's back") {
  def d = ready(); d.off(); drainSets(d); d.poll(); answerAll(d, [Mode: 1, SetTemperature: "40.0"])
  outage(d); d.on(); failSet(d)
  d.poll(); answer(d, 200, heaterState([Mode: 1, SetTemperature: "40.0"]))
  [drainSets(d) == [[Mode: 2], [SetTemperature: 70]] && !d.state.missed, [d.state.missed, d.logs]]
}

test("catch-up: Save Preferences drops commands missed earlier instead of sending them") {
  def d = ready(); d.setAutoOffTimer(1); outage(d); d.advance(60000L); d.timerDone(); failSet(d)
  boolean had = d.state.missed as boolean
  d.updated(); def sent = drainSets(d)
  [had && sent == [] && !d.state.missed && d.logs.any { it.contains("dropped commands") }, [had, sent, d.state.missed, d.logs]]
}

test("catch-up: a timer that ended while unreachable still gets its Off") {
  def d = ready(); d.setAutoOffTimer(1); outage(d); d.advance(60000L); d.timerDone(); failSet(d)
  d.poll(); answer(d, 200, heaterState())
  [drainSets(d) == [[Mode: 1]], d.logs]
}

test("catch-up: the latest command wins (On then Off while unreachable means Off)") {
  def d = ready([port: 49153]); outage(d); d.setHeaterMode("low"); failSet(d); d.off(); failSet(d)
  d.poll(); answer(d, 200, heaterState())
  [drainSets(d) == [[Mode: 1]], d.state]
}

test("catch-up: a missed setpoint is applied") {
  def d = ready(); outage(d); d.setHeatingSetpoint(74); failSet(d)
  d.poll(); answer(d, 200, heaterState())
  [drainSets(d) == [[SetTemperature: 74]], d.state]
}

test("catch-up: a later command that gets through replaces the missed one") {
  def d = ready(); outage(d); d.setHeaterMode("low"); failSet(d)
  d.setHeaterMode("ecoSmart"); drainSets(d)            // the heater is back and takes this one
  d.poll(); answer(d, 200, heaterState([Mode: 4]))
  [d.pending.isEmpty() && !d.state.missed, [d.pending, d.state.missed]]
}

test("restart: back in Frost Protect after heating raises resumedInFrostProtect and a warning, and stays put") {
  def d = ready(); outage(d)
  d.poll(); answer(d, 200, heaterState([Mode: 1, SetTemperature: "40.0"]))
  def ev = d.events.find { it.name == "resumedInFrostProtect" }
  [ev?.value == "true" && ev.isStateChange && d.attrs.heaterMode == "frostProtect" && d.pending.isEmpty() &&
   d.logs.any { it.startsWith("warn") && it.contains("came back in Frost Protect") }, [ev, d.pending, d.logs]]
}

test("restart: a missed heating command isn't applied after a restart into Frost Protect") {
  def d = ready(); outage(d); d.setHeatingSetpoint(72); failSet(d); d.setHeaterMode("low"); failSet(d)
  d.poll(); answer(d, 200, heaterState([Mode: 1, SetTemperature: "40.0"]))
  [d.pending.isEmpty() && !d.state.missed && d.state.comfortF == 72 && d.logs.any { it.contains("wasn't applied") }, [d.pending, d.state]]
}

test("restart: back in the same mode raises nothing") {
  def d = ready(); outage(d); d.poll(); answer(d, 200, heaterState())
  [!named(d, "resumedInFrostProtect").contains("true"), d.events]
}

test("restart: our own Frost Protect command isn't mistaken for one") {
  def d = ready(); d.state.eventsSeen = true; d.state.sid = "uuid:x"
  d.setHeaterMode("frostProtect"); drainSets(d)
  d.poll(); answerAll(d, [Mode: 1, SetTemperature: "40.0"])
  [!named(d, "resumedInFrostProtect").contains("true"), d.events]
}

test("restart: with events working, Frost Protect showing up in a poll with no event counts") {
  def d = ready(); d.state.eventsSeen = true; d.state.sid = "uuid:x"
  d.advance(10 * 60000L)
  d.poll(); answerAll(d, [Mode: 1, SetTemperature: "40.0"])
  [named(d, "resumedInFrostProtect") == ["true"], d.events]
}

test("restart: without events known to work, a poll change alone doesn't count (could be the buttons)") {
  def d = ready(); d.advance(10 * 60000L)
  d.poll(); answerAll(d, [Mode: 1, SetTemperature: "40.0"])
  [!named(d, "resumedInFrostProtect").contains("true"), d.events]
}

// As a hub really delivers it (captured 2026-12-22): no `status`, and the status line is a header name
@groovy.transform.Field Map REFUSED = [headers: ["HTTP/1.1 412 PRECONDITION FAILED": null, "CONTENT-LENGTH": "58"]]

test("restart: a refused subscription renewal counts") {
  def d = ready(); d.state.sid = "uuid:old"
  d.subscribeResponse(gcl.loadClass("FakeHubResponse").newInstance(description: JsonOutput.toJson(REFUSED)))
  boolean polls = d.scheduled.poll == 1
  d.poll(); answerAll(d, [Mode: 1, SetTemperature: "40.0"])
  [polls && named(d, "resumedInFrostProtect") == ["true"], d.events]
}

test("restart: resumedInFrostProtect goes back to false once it leaves Frost Protect") {
  def d = ready(); outage(d); d.poll(); answer(d, 200, heaterState([Mode: 1, SetTemperature: "40.0"]))
  d.on(); drainSets(d); d.poll(); answerAll(d)
  [d.attrs.resumedInFrostProtect == "false", d.attrs]
}

// ── Overheat protection (limit 74 °F, so setpoints top out at 72) ──────────

// Answers SetAttributes and drops reads, so a test controls every reading itself
def setsOnly = { d ->
  List sent = []; int guard = 0
  while (d.pending && guard++ < 50) {
    if (d.pending[0][2].action == "SetAttributes") { def (p, data) = answer(d, 200, setOk); sent << data.step }
    else d.pending.remove(0)
  }
  sent
}
def reading = { d, def temp, Map more = [:] -> d.poll(); answer(d, 200, heaterState([Temperature: temp.toString()] + more)); setsOnly(d) }
def lim74 = { Map more = [:] -> def d = ready([maxRoomTemp: 74] + more, [SetTemperature: "72.0"]); setsOnly(d); d.events.clear(); d.logs.clear(); d }
def stage = { d -> d.attrs.overheatProtection }

test("overheat cap: a setpoint command above limit - 2 is capped, with a warning") {
  def d = lim74(); d.setHeatingSetpoint(80)
  [setsOnly(d) == [[SetTemperature: 72]] && d.logs.any { it.contains("above what your room limit allows; set to 72°F. To allow higher, raise Highest room temperature allowed") }, d.logs]
}

test("overheat cap: a high setpoint from the heater's buttons is set back") {
  def d = lim74(); List a = reading(d, "66.0", [SetTemperature: "80.0"])
  List b = reading(d, "66.0", [SetTemperature: "80.0"])     // a minute hasn't passed: not sent twice
  [a == [[SetTemperature: 72]] && b == [] && d.logs.any { it.contains("setpoint 80°F is above what your room limit allows") && it.contains("raise Highest room temperature allowed") }, [a, b, d.logs]]
}

test("overheat cap: leaving Frost Protect never restores a setpoint above the cap") {
  def d = ready([:], [SetTemperature: "80.0"]); setsOnly(d)                 // remembered 80 under the default limit
  d.settingsMap.maxRoomTemp = 74
  reading(d, "60.0", [Mode: 1, SetTemperature: "40.0"])
  d.on()
  [setsOnly(d) == [[Mode: 2], [SetTemperature: 72]], d.state.comfortF]
}

test("overheat cap: continuous Run (RunMode 1) is ended by setting the capped setpoint") {
  def d = lim74(); List a = reading(d, "66.0", [RunMode: 1])
  [a == [[SetTemperature: 72]] && d.logs.any { it.contains("continuous Run") }, [a, d.logs]]
}

test("overheat 1: over the limit while heating lowers the setpoint, keeps the mode") {
  def d = lim74(); List a = reading(d, "75.0", [SetTemperature: "72.0"])
  [a == [[SetTemperature: 70]] && stage(d) == "setpointLowered" && d.logs.any { it.startsWith("warn") }, [a, d.attrs, d.logs]]
}

test("overheat 1: back under the limit is normal again; the setpoint stays lowered") {
  def d = lim74(); reading(d, "75.0", [SetTemperature: "72.0"])
  List a = reading(d, "73.0", [SetTemperature: "70.0"])
  [a == [] && stage(d) == "normal" && d.state.comfortF == 70, [a, d.attrs, d.state.comfortF]]
}

test("overheat 2: still over 30 minutes after lowering means Frost Protect") {
  def d = lim74(); reading(d, "75.0")
  d.advance(29 * 60000L); List early = reading(d, "75.0", [SetTemperature: "70.0"])
  d.advance(2 * 60000L);  List late = reading(d, "75.0", [SetTemperature: "70.0"])
  [early == [] && late == [[Mode: 1]] && stage(d) == "frostProtect", [early, late, d.attrs]]
}

test("overheat 2: the third time over the limit in 24 hours goes straight to Frost Protect") {
  def d = lim74()
  2.times { reading(d, "75.0"); d.advance(60 * 60000L); reading(d, "72.0", [SetTemperature: "70.0"]); d.advance(60 * 60000L) }
  List third = reading(d, "75.0", [SetTemperature: "70.0"])
  [third == [[Mode: 1]] && stage(d) == "frostProtect", [third, d.state.ohTrips]]
}

test("overheat 2: trips older than 24 hours don't count") {
  def d = lim74()
  2.times { reading(d, "75.0"); d.advance(10 * 60000L); reading(d, "72.0", [SetTemperature: "70.0"]) }
  d.advance(25 * 60 * 60000L)
  List next = reading(d, "75.0", [SetTemperature: "70.0"])
  [next == [[SetTemperature: 68]] && stage(d) == "setpointLowered", [next, d.attrs]]
}

def toStage2 = { d -> reading(d, "75.0"); d.advance(31 * 60000L); reading(d, "75.0", [SetTemperature: "70.0"])
                 reading(d, "75.0", [Mode: 1, SetTemperature: "40.0"]) }   // first reading in Frost Protect: the baseline

test("overheat 3: still climbing 3 °F over the limit in Frost Protect raises the emergency, alert only by default") {
  def d = lim74(); toStage2(d)
  List a = reading(d, "77.0", [Mode: 1, SetTemperature: "40.0"])
  [a == [] && stage(d) == "emergency" && d.logs.any { it.contains("EMERGENCY") && it.contains("can't turn it fully off") }, [a, d.attrs, d.logs]]
}

test("overheat 3: with Emergency off on and confirmed, the heater is really turned off") {
  def d = lim74([emergencyOff: true, emergencyOffConfirmed: true]); toStage2(d)
  List a = reading(d, "77.0", [Mode: 1, SetTemperature: "40.0"])
  [a == [[Mode: 0]] && stage(d) == "emergency", [a, d.logs]]
}

test("overheat 3: Emergency off without the confirmation only alerts") {
  def d = lim74([emergencyOff: true, emergencyOffConfirmed: false]); toStage2(d)
  List a = reading(d, "77.0", [Mode: 1, SetTemperature: "40.0"])
  [a == [] && stage(d) == "emergency", [a, d.logs]]
}

test("overheat 3: still climbing an hour into Frost Protect, even under +3 °F, is an emergency") {
  def d = lim74(); toStage2(d)
  d.advance(30 * 60000L); reading(d, "75.5", [Mode: 1, SetTemperature: "40.0"])
  boolean notYet = stage(d) == "frostProtect"
  d.advance(31 * 60000L); reading(d, "76.0", [Mode: 1, SetTemperature: "40.0"])
  [notYet && stage(d) == "emergency", d.attrs]
}

test("overheat 3: a room cooling in Frost Protect is no emergency") {
  def d = lim74(); toStage2(d)
  d.advance(90 * 60000L); reading(d, "74.5", [Mode: 1, SetTemperature: "40.0"])
  [stage(d) == "frostProtect", d.attrs]
}

test("overheat: turning heat back on ends Frost Protect; the trips stay counted") {
  def d = lim74(); toStage2(d)
  d.on(); setsOnly(d)
  boolean cleared = stage(d) == "normal"
  reading(d, "72.0", [SetTemperature: "70.0"]); d.advance(60 * 60000L)
  List second = reading(d, "75.0", [SetTemperature: "70.0"])  // second trip today: lower again
  reading(d, "72.0", [SetTemperature: "68.0"]); d.advance(60 * 60000L)
  List third = reading(d, "75.0", [SetTemperature: "68.0"])   // third: straight to Frost Protect
  [cleared && second == [[SetTemperature: 68]] && third == [[Mode: 1]], [d.attrs, second, third]]
}

test("overheat: turning heat on at the heater's buttons ends Frost Protect too") {
  def d = lim74(); toStage2(d)
  reading(d, "73.0", [Mode: 2, SetTemperature: "70.0"])
  [stage(d) == "normal", d.attrs]
}

test("overheat: a hot room with the heater off or in Frost Protect raises nothing (summer)") {
  def d = lim74(); reading(d, "60.0", [Mode: 1, SetTemperature: "40.0"])
  d.events.clear()
  3.times { d.advance(60 * 60000L); reading(d, "85.0", [Mode: 1, SetTemperature: "40.0"]) }
  [stage(d) in [null, "normal"] && !d.events.any { it.name == "overheatProtection" }, d.events]
}

test("overheat: a °C limit is converted (23.3 °C is 74 °F)") {
  def d = fresh([maxRoomTemp: 23.3]); d.location.temperatureScale = "C"
  d.setHeatingSetpoint(30)
  [setsOnly(d) == [[SetTemperature: 72]], d.logs]
}

test("preferences: turning Emergency off off withdraws its confirmation") {
  def d = ready([emergencyOff: false, emergencyOffConfirmed: true]); d.updated()
  [d.settingsMap.emergencyOffConfirmed == "false", d.settingsMap]
}

test("celsius heater: setpoints are sent in °C") {
  def d = fresh(); d.poll(); answerAll(d, [TempUnit: 0, Temperature: "20.0", SetTemperature: "21.0"])
  d.setHeatingSetpoint(72)
  Map step = d.pending[0][2].step
  [d.pending[0][1].body.contains("&lt;value&gt;22&lt;/value&gt;") && step == [SetTemperature: 72], d.pending[0][1].body]
}

// ── Health and ports ──────────────────────────────────────────────────────

test("health: one failed poll stays online; two go offline") {
  def d = ready([port: 49153])
  d.poll(); noAnswer(d); d.pending.clear()
  def after1 = d.attrs.healthStatus
  d.poll(); noAnswer(d); d.pending.clear()
  [after1 == "online" && d.attrs.healthStatus == "offline", [after1, d.attrs.healthStatus]]
}

test("health: offline after last being seen off says the power button is needed") {
  def d = ready([port: 49153, offAction: "off", offConfirmed: true]); d.poll(); answerAll(d, [Mode: 0])
  2.times { d.poll(); noAnswer(d); d.pending.clear() }
  [d.attrs.healthStatus == "offline" && d.logs.any { it.contains("press its power button") }, d.logs]
}

test("health: back online after a good answer, and live updates are asked for again") {
  def d = ready([port: 49153]); d.state.sid = "uuid:old"
  2.times { d.poll(); noAnswer(d); d.pending.clear() }
  d.poll(); answerAll(d)
  [d.attrs.healthStatus == "online" && d.state.sid == null && d.scheduled.subscribe == 2, [d.attrs.healthStatus, d.state, d.scheduled]]
}

test("ports: with no port set, a failure moves on to the next port") {
  def d = ready()
  List seen = []
  5.times { d.poll(); seen << (d.pending[0][1].uri.split(":")[-1] as int); noAnswer(d, "Connection refused"); d.pending.clear() }
  [seen == [49153, 49152, 49154, 49155, 49153], seen]
}

test("ports: no answer at all (heater off or dropped a request) keeps the port") {
  def d = ready()
  List seen = []
  3.times { d.poll(); seen << (d.pending[0][1].uri.split(":")[-1] as int); noAnswer(d); d.pending.clear() }
  [seen == [49153, 49153, 49153], seen]
}

test("transport: a dropped request is retried once, and a good retry counts as no failure") {
  def d = ready([port: 49153]); d.on(); d.setHeatingSetpoint(68)
  answer(d, 408, "192.0.2.37:49153 failed to respond")
  def retry = d.pending.find { it[2].retried }
  answer(d, 200, setOk)
  [retry?.get(2)?.step != null && d.state.failures == 0 && !d.state.missed && d.attrs.healthStatus == "online", [retry?.get(2), d.state]]
}

test("transport: requests ask the heater to close the connection, and steps are a second apart") {
  def d = ready([port: 49153]); d.setHeaterMode("low"); d.setHeatingSetpoint(66)
  long t0 = d.now()
  def first = d.pending[0][1]
  answer(d, 200, setOk)
  [first.headers.Connection == "close" && d.now() - t0 >= 1000 && d.pending[0][2].step == [SetTemperature: 66], [first.headers, d.now() - t0, d.pending*.get(2)]]
}

test("health: replies that arrive together after an outage log back online once") {
  def d = ready([port: 49153])
  2.times { d.poll(); noAnswer(d); d.pending.clear() }
  d.refresh(); d.poll(); answerAll(d)
  [d.logs.count { it.contains("back online") } == 1, d.logs.findAll { it.contains("online") }]
}

test("ports: a port set in Preferences is kept") {
  def d = ready([port: 49155]); d.initialize(); d.pending.clear()
  3.times { d.poll(); noAnswer(d); d.pending.clear() }
  d.poll()
  [d.pending[0][1].uri.endsWith(":49155"), d.pending[0][1].uri]
}

test("initialize: no IP address means offline and no requests") {
  def d = fresh([ipAddress: ""]); d.initialize()
  [d.pending.isEmpty() && d.attrs.healthStatus == "offline", d.attrs]
}

test("initialize: polls on the chosen interval and advertises off/heat") {
  def d = fresh([pollMinutes: "10"]); d.initialize()
  [d.scheduled.pollTick == "every 10 minutes" && d.attrs.supportedThermostatModes == '["off","heat"]', [d.scheduled, d.attrs]]
}

// ── Live updates ──────────────────────────────────────────────────────────

test("events: a pushed attribute list updates the device") {
  def d = ready()
  String body = '<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0"><e:property><attributeList>' +
                esc("<attribute><name>Mode</name><value>3</value></attribute><attribute><name>Temperature</name><value>66.0</value></attribute>") +
                '</attributeList></e:property></e:propertyset>'
  d.parse(JsonOutput.toJson([body: body, headers: [SID: "uuid:x"]]))
  [d.attrs.heaterMode == "low" && d.attrs.temperature == 66.0 && d.pending.isEmpty(), d.attrs]
}

test("events: a real basicevent push (value with prevalue and ts) updates the setpoint") {
  def d = ready()
  String body = '<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0">\n<e:property>\n<attributeList>' +
                esc("<attribute><name>SetTemperature</name><value>64.0</value><prevalue>65.0</prevalue><ts>1797533967</ts></attribute>") +
                '</attributeList>\n</e:property>\n</e:propertyset>\n'
  d.parse(JsonOutput.toJson([body: body, headers: [SID: "uuid:x"]]))
  [d.attrs.heatingSetpoint == 64 && d.pending.isEmpty(), d.attrs]
}

// Room temperature from a push, the way the heater sends it
def pushTemp = { d, String t ->
  d.parse(JsonOutput.toJson([body: '<e:propertyset><e:property><attributeList>' +
          esc("<attribute><name>Temperature</name><value>${t}</value></attribute>") + '</attributeList></e:property></e:propertyset>']))
}

test("temperature: flipping across a degree isn't reported") {
  def d = ready()   // shows 63.0
  ["64.0", "63.0", "64.0", "63.0"].each { d.advance(60000L); pushTemp(d, it) }
  [named(d, "temperature").isEmpty() && d.attrs.temperature == 63.0 && d.state.tempPending == null && !d.scheduled.settleTemperature, [named(d, "temperature"), d.state, d.scheduled]]
}

test("temperature: a 1 °F change is reported once it has held for 5 minutes") {
  def d = ready()
  pushTemp(d, "64.0")
  boolean waiting = named(d, "temperature").isEmpty() && d.scheduled.settleTemperature == 300
  d.advance(300000L); d.settleTemperature()
  [waiting && named(d, "temperature") == [64.0] && !d.scheduled.settleTemperature, [waiting, named(d, "temperature"), d.scheduled]]
}

test("temperature: a held change is reported on the next reading if the settle timer was lost") {
  def d = ready()
  pushTemp(d, "64.0"); d.scheduled.clear()
  d.advance(301000L); pushTemp(d, "64.0")
  [named(d, "temperature") == [64.0], named(d, "temperature")]
}

test("temperature: the heater's 2 °F flips aren't reported either") {
  def d = ready()   // shows 63.0
  ["65.0", "63.0", "61.0", "63.0"].each { d.advance(60000L); pushTemp(d, it) }
  [named(d, "temperature").isEmpty() && d.attrs.temperature == 63.0, named(d, "temperature")]
}

test("temperature: a change of 3 °F or more is reported at once") {
  def d = ready()
  pushTemp(d, "66.0")
  [named(d, "temperature") == [66.0], named(d, "temperature")]
}

test("temperature: operating state follows the raw reading, not the one shown") {
  def d = ready([:], [SetTemperature: "64.0"])   // room 63, setpoint 64: heating
  boolean before = d.attrs.thermostatOperatingState == "heating"
  pushTemp(d, "64.0")                            // not shown yet, but the heater's thermostat sees it
  [before && d.attrs.temperature == 63.0 && d.attrs.thermostatOperatingState == "idle", d.attrs]
}

test("temperature: overheat protection acts on the raw reading at once") {
  def d = ready([maxRoomTemp: 63], [SetTemperature: "60.0"])   // room 63, at the limit
  d.pending.clear()
  pushTemp(d, "64.0")   // a 1 °F rise: not shown yet, but over the limit
  [d.attrs.temperature == 63.0 && d.attrs.overheatProtection == "setpointLowered", [d.attrs, d.state]]
}

test("events: a push without attributes asks for the full state") {
  def d = ready()
  d.parse(JsonOutput.toJson([body: '<e:propertyset><e:property><BinaryState>0</BinaryState></e:property></e:propertyset>']))
  [d.scheduled.poll == 1, d.scheduled]
}

test("subscribe: first time sends CALLBACK to the hub; later ones renew by SID") {
  def d = ready(); d.subscribe()
  Map first = d.hubCommands[0].params
  d.subscribeResponse(gcl.loadClass("FakeHubResponse").newInstance(description: JsonOutput.toJson([headers: ["HTTP/1.1 200 OK": null, SID: "uuid:abc"]])))
  d.subscribe()
  Map second = d.hubCommands[1].params
  [first.method == "SUBSCRIBE" && first.path == "/upnp/event/basicevent1" && first.headers.CALLBACK == "<http://192.0.2.2:39501/>" && first.headers.NT == "upnp:event" &&
   second.headers.SID == "uuid:abc" && !second.headers.CALLBACK && d.scheduled.subscribe == 1500, [first, second]]
}

test("subscribe: a refused renewal starts a new subscription") {
  def d = ready(); d.state.sid = "uuid:old"
  d.subscribeResponse(gcl.loadClass("FakeHubResponse").newInstance(description: JsonOutput.toJson(REFUSED)))
  [d.state.sid == null && d.scheduled.subscribe == 2, [d.state, d.scheduled]]
}

test("subscribe: an answer with a plain status, or with nothing readable, is handled") {
  def d = ready(); d.state.sid = "uuid:old"
  d.subscribeResponse(gcl.loadClass("FakeHubResponse").newInstance(description: JsonOutput.toJson([headers: [:]])))
  boolean kept = d.state.sid == "uuid:old"
  d.subscribeResponse(gcl.loadClass("FakeHubResponse").newInstance(description: JsonOutput.toJson([status: 412, headers: [:]])))
  [kept && d.state.sid == null, d.state]
}

test("definition: runs one thing at a time, so a reply can't restore state another run cleared") {
  String src = new File(args[0]).text
  [src =~ /singleThreaded:\s*true/ ? true : false, "singleThreaded missing"]
}

test("subscribe: off in Preferences means no subscription") {
  def d = ready([useEvents: false]); d.subscribe()
  [d.hubCommands.isEmpty(), d.hubCommands]
}

// ── Units ─────────────────────────────────────────────────────────────────

test("celsius hub: readings converted; a setpoint in °C is sent in °F") {
  def d = fresh(); d.location.temperatureScale = "C"
  d.poll(); answerAll(d)
  boolean shown = d.attrs.temperature == 17.2 && d.attrs.heatingSetpoint == 21
  d.setHeatingSetpoint(22)
  [shown && drainSets(d) == [[SetTemperature: 72]], d.attrs]
}

test("celsius heater: a heater set to °C is read correctly on a °F hub") {
  def d = fresh(); d.poll(); answerAll(d, [TempUnit: 0, Temperature: "20.0", SetTemperature: "21.0"])
  [d.attrs.temperature == 68.0 && d.attrs.heatingSetpoint == 70, d.attrs]
}

// ── Packaging ─────────────────────────────────────────────────────────────

test("version: driver header, VERSION and manifest agree") {
  String src = driverFile.text
  String v = (src =~ /VERSION = "([^"]+)"/)[0][1]
  [v == manifest.version, [v, manifest.version]]
}

def pushAttrs = { d, Map a ->
  d.parse(JsonOutput.toJson([body: '<e:propertyset><e:property><attributeList>' +
          esc(a.collect { k, v -> "<attribute><name>${k}</name><value>${v}</value></attribute>" }.join("")) + '</attributeList></e:property></e:propertyset>']))
}

test("runMode: shows the heater's continuous Run, on and off") {
  def d = ready()
  def off0 = d.attrs.runMode
  reading(d, "63.0", [RunMode: 1, SetTemperature: "85.0"])
  def on = d.attrs.runMode
  reading(d, "63.0", [RunMode: 0])
  [off0 == "off" && on == "on" && d.attrs.runMode == "off" && d.logs.any { it.contains("continuous Run is on") }, [off0, on, d.attrs.runMode]]
}

test("runMode: a pushed 85 °F setpoint without RunMode checks the heater") {
  def d = ready(); d.scheduled.clear()
  pushAttrs(d, [SetTemperature: "84.0"])
  def at84 = d.scheduled.poll
  pushAttrs(d, [SetTemperature: "85.0"])
  [at84 == null && d.scheduled.poll == 2, [at84, d.scheduled]]
}

test("events: each regular check renews the subscription, so a restarted heater is caught") {
  def d = ready(); d.scheduled.remove("subscribe")
  d.pollTick()
  def on = d.scheduled.subscribe
  d.settingsMap.useEvents = false; d.scheduled.remove("subscribe")
  d.pollTick()
  [on == 3 && d.scheduled.subscribe == null, [on, d.scheduled]]
}


test("overheat 1: with the setpoint already at the heater's lowest (60 °F), goes straight to Frost Protect") {
  def d = lim74(); List a = reading(d, "75.0", [SetTemperature: "60.0"])
  [a == [[Mode: 1]] && stage(d) == "frostProtect", [a, d.attrs, d.logs]]
}

test("overheat cap: a room limit under 62 °F holds 60 and warns on save") {
  def d = ready([maxRoomTemp: 60]); d.logs.clear()
  d.updated()
  d.setHeatingSetpoint(70)
  [drainSets(d).contains([SetTemperature: 60]) && d.logs.any { it.contains("too low to keep the setpoint under it") }, d.logs]
}

// ── Schedules stored in the heater ────────────────────────────────────────

// Reads the heater's schedules (the heater holds `rs`), then forgets the logs
def holding = { List rs, Map settings = [:] ->
  def d = ready(settings); d.state.remove("rules"); d.refresh()
  while (d.pending) { String a = d.pending[0][2].action; answer(d, 200, a == "GetRules" ? rulesReply(rs) : a == "GetInformation" ? info : a == "GetSignalStrength" ? signal : heaterState()) }
  d
}
def sentRules = { d -> d.unescape(d.pending[0][1].body as String) }

test("schedules: asks for all of them (with no argument the heater wrongly says there are none)") {
  def d = fresh(); d.refresh()
  def p = d.pending.find { it[2].action == "GetRules" }[1]
  [p.path == "/upnp/control/rules1" && p.body.contains("<ruleList>all</ruleList>") && p.headers.SOAPACTION == '"urn:Belkin:service:rules:1#GetRules"', p]
}

test("schedules: one left by the Wemo app is shown and warned about once") {
  def d = holding([leftover])
  int warned = d.logs.count { it.startsWith("warn") && it.contains("even without Hubitat") }
  d.refresh(); d.pending.removeAll { it[2].action != "GetRules" }; answer(d, 200, rulesReply([leftover]))
  [d.attrs.storedSchedules == "Heat: every day 9:30 PM–7:00 AM, High 66.0°F" && warned == 1 && d.logs.count { it.contains("even without Hubitat") } == 1, [d.attrs, d.logs]]
}

test("schedules: none reads as none, and either empty answer counts") {
  def d = holding([]); def a = d.attrs.storedSchedules
  def e = holding([leftover]); e.refresh(); e.pending.removeAll { it[2].action != "GetRules" }
  answer(e, 200, envelope("GetRules", "<ruleList>" + esc("<errorCode>-501</errorCode><errorString>RuleList is Empty!</errorString>") + "</ruleList>"))
  [a == "none" && e.attrs.storedSchedules == "none", [a, e.attrs]]
}

test("schedules: a disabled one and part of a week read right") {
  def d = holding([[id: "x", name: "Den", days: "monday,friday", from: 0, secs: 43200, mode: "Low", enabled: false]])
  [d.attrs.storedSchedules == "Den: Mon Fri 12:00 AM–12:00 PM, Low 66.0°F (disabled)" && !d.logs.any { it.startsWith("warn") }, [d.attrs, d.logs]]
}

test("schedules: read again every half hour, not at every check") {
  def d = holding([]); d.poll(); def soon = actions(d).contains("GetRules"); answerAll(d)
  d.advance(31 * 60000L); d.poll()
  [!soon && actions(d).contains("GetRules"), actions(d)]
}

test("set schedule: sends a whole rule that ends in Frost Protect, and reports what the heater then holds") {
  def d = holding([]); d.logs.clear()
  d.setStoredSchedule("21:30", "7:00 AM", "ecoSmart", 66, "weekdays", "Night")
  String b = sentRules(d)
  boolean sent = b.contains("<id>hubitat1</id><name>Night</name>") && b.contains("<when-time>77400</when-time><when-duration>34200</when-duration>") &&
    b.contains("<when-days>monday,tuesday,wednesday,thursday,friday</when-days>") && b.contains("Mode='EcoSmart' attribute.SetTemperature=66 ") &&
    b.contains("<action-done><![CDATA[attribute.Mode='FrostProtect' attribute.SetTemperature=40 ")
  answer(d, 200, envelope("SetRules", "<ruleList>ok</ruleList>"))
  answer(d, 200, rulesReply([[id: "hubitat1", name: "Night", mode: "EcoSmart"]]))
  [sent && d.logs.count { it.startsWith("warn") && it.contains("runs even without Hubitat") } == 1, [b, d.logs]]
}

test("set schedule: the same name replaces, a new name gets a free id") {
  def d = holding([leftover, [id: "hubitat1", name: "Den"]])
  d.setStoredSchedule("6:00", "8:00", "high", 65); String same = sentRules(d); d.pending.clear()
  d.setStoredSchedule("6:00", "8:00", "high", 65, null, "New"); String other = sentRules(d)
  [same.contains("<id>heat</id>") && other.contains("<id>hubitat2</id>"), [same, other]]
}

test("set schedule: the setpoint stays under the room limit") {
  def d = holding([], [maxRoomTemp: 74])
  d.setStoredSchedule("6:00", "8:00", "high", 80); String hi = sentRules(d); d.pending.clear()
  d.setStoredSchedule("6:00", "8:00", "high", 50); String lo = sentRules(d)
  [hi.contains("SetTemperature=72 ") && lo.contains("SetTemperature=60 "), [hi, lo]]
}

test("set schedule: bad input sends nothing and says why") {
  def d = holding([]); d.logs.clear()
  [["25:00", "7:00", "high", 66], ["9", "7:00", "high", 66], ["13 PM", "7:00", "high", 66], ["7:00", "7:00 AM", "high", 66], ["6:00", "7:00", "off", 66],
   ["6:00", "7:00", "frostProtect", 66], ["6:00", "7:00", "high", "x"], ["6:00", "7:00", "high", 66, "mon,blah"], ["6:00", "7:00", "high", 66, null, "all"]].each { d.setStoredSchedule(*it) }
  [d.pending.isEmpty() && d.logs.count { it.contains("stored schedule not set") } == 9, [actions(d), d.logs]]
}

test("set schedule: times and days in the forms people type") {
  def d = fresh()
  List t = ["21:30", "9:30 PM", "9:30pm", "9 p.m.", "12:00 AM", "12 pm", "0:05"].collect { d.secondsOfDay(it) }
  List days = ["mon, Tuesday,thurs", "weekends", "", "Every day"].collect { d.daysFrom(it)?.size() }
  [t == [77400, 77400, 77400, 75600, 0, 43200, 300] && days == [3, 2, 7, 7], [t, days]]
}

test("set schedule: warns when it overlaps or touches another, across midnight and the week's end too") {
  def warned = { Map other, List args -> def d = holding([other]); d.logs.clear(); d.setStoredSchedule(*args); d.pending.size() == 1 && d.logs.any { it.contains("no gap between them") } }
  Map night = [id: "n", name: "Night"], sunday = [id: "n", name: "Night", days: "sunday"]
  List got = [warned(night, ["7:00", "8:00", "high", 65, null, "Day"]), warned(night, ["6:00", "8:00", "high", 65, "tue", "Day"]), warned(sunday, ["7:00", "8:00", "high", 65, "mon", "Day"]),
              warned(night, ["7:05", "21:25", "high", 65, null, "Day"]), warned(sunday, ["7:00", "8:00", "high", 65, "tue", "Day"]), warned(night, ["7:00", "8:00", "high", 65, null, "Night"]),
              warned(night + [enabled: false], ["7:00", "8:00", "high", 65, null, "Day"])]
  [got == [true, true, true, false, false, false, false], got]
}

test("delete schedule: by name or all, sent as rules with only an id") {
  def d = holding([leftover, [id: "b", name: "Den"]])
  d.deleteStoredSchedule("heat"); String one = sentRules(d); d.pending.clear()
  d.deleteStoredSchedule("all"); String all = sentRules(d); d.pending.clear()
  d.deleteStoredSchedule("nope")
  [one.contains("<rule><id>heat</id></rule></rules>") && !one.contains("<id>b</id>") && all.contains("<rule><id>heat</id></rule><rule><id>b</id></rule>") && d.pending.isEmpty(), [one, all]]
}

test("delete schedule: if the heater says yes but keeps it, the log says it was NOT deleted") {
  def d = holding([leftover]); d.logs.clear()
  d.deleteStoredSchedule("Heat"); answer(d, 200, envelope("SetRules", "<ruleList>Successful!</ruleList>")); answer(d, 200, rulesReply([leftover]))
  [d.logs.any { it.startsWith("warn") && it.contains("was NOT deleted") }, d.logs]
}

test("schedules: a change the heater misses is warned about and not sent later") {
  def d = holding([]); d.logs.clear()
  d.setStoredSchedule("6:00", "8:00", "high", 65); noAnswer(d)
  boolean warned = d.logs.any { it.contains("may not have been saved") }
  d.poll(); answerAll(d)
  [warned && !d.state.missed && !actions(d).contains("SetRules"), [d.logs, d.state]]
}

println "\n${ran - failures}/${ran} passed"
if (failures) System.exit(1)
