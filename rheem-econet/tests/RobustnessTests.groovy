/**
 * Units nobody has tested yet (gas, tankless, electric-only, zoned) will send records
 * shaped differently from the fixtures. Whatever they send, a poll and every command
 * must not throw: each test strips or reshapes one field at a time, polls, runs every
 * command, and fails on any exception.
 */
class RobustnessTests {
    static final List<Map> KINDS = SelectionTests.KINDS

    // Commands and the arguments to try, per driver
    static final Map COMMANDS = [
        "EcoNetThermostat.groovy": [
            ["heat"], ["cool"], ["auto"], ["off"], ["emergencyHeat"], ["fanOnly"], ["fanAuto"], ["fanOn"],
            ["fanCirculate"], ["setHeatingSetpoint", 68], ["setCoolingSetpoint", 76], ["setFanSpeed", "high"],
            ["setThermostatMode", "auto"], ["setThermostatFanMode", "on"], ["setAwayMode", "away"],
            ["setDehumidifierSetpoint", 50], ["refresh"],
        ],
        "EcoNetWaterHeater.groovy": [
            ["on"], ["off"], ["heat"], ["auto"], ["cool"], ["emergencyHeat"], ["setHeatingSetpoint", 120],
            ["setWaterHeaterMode", "heat pump"], ["setWaterHeaterMode", "vacation"], ["setThermostatMode", "heat"],
            ["setAwayMode", "home"], ["fetchUsage"], ["refresh"],
        ],
    ]

    // Ways a field might arrive: missing, null, empty string, empty map, a map with no value,
    // a bare string where a map is expected, an out-of-range index
    static final List<Closure> MANGLERS = [
        { Map r, String k -> r.remove(k) },
        { Map r, String k -> r[k] = null },
        { Map r, String k -> r[k] = "" },
        { Map r, String k -> r[k] = [:] },
        { Map r, String k -> r[k] = [constraints: [:]] },
        { Map r, String k -> r[k] = "unexpected" },
        { Map r, String k -> r[k] = [value: 99, constraints: [enumText: []]] },
        { Map r, String k -> r[k] = [value: "n/a", constraints: [lowerLimit: "low", upperLimit: "high", enumText: [null, 7]]] },
        { Map r, String k -> r[k] = [value: 0, constraints: [lowerLimit: 0, upperLimit: 1, enumText: [null, 7]]] },
    ]

    static void exercise(Map kind, Map record, String label) {
        def ctx = Fixtures.connected(kind.file, Fixtures.account([record]))
        ctx.api.usage = [energyUsage: ["2027-01-15": [1: 0.1]]]
        try {
            ctx.d.exec("initialize")
            ctx.d.exec("fetchEquipment")
            COMMANDS[kind.file].each { cmd ->
                ctx.d.exec(cmd[0] as String, *(cmd.drop(1)))
            }
            ctx.d.advance(70_000)
            ctx.d.exec("fetchEquipment")
            // The fake API never fails, so "couldn't reach EcoNet" or "couldn't read" here
            // is an exception the driver caught; "[C@" is a String's char array leaking out
            def swallowed = ctx.d.log.lines.findAll { it.msg.contains("couldn't reach EcoNet") || it.msg.contains("couldn't read") || it.msg.contains("exception") || it.msg.contains("[C@") }
            if (swallowed) throw new AssertionError("${label}: ${swallowed[0].msg}")
        } catch (AssertionError e) {
            throw e
        } catch (Throwable t) {
            def where = t.stackTrace.find { it.fileName?.contains("EcoNet") }
            throw new AssertionError("${label}: ${t.class.simpleName}: ${t.message} at ${where}")
        }
    }

    void testEveryFieldMissingOrMisshapen() {
        def failures = []
        KINDS.each { k ->
            def base = k.make([:])
            if (k.key == "waterHeater") {
                base.putAll(Fixtures.waterHeater([enabled: 1, leakInstalled: 1, valve: "Shut-OFF Valve - Open",
                                                  tank: 90, combustion: 80]))
                base["@DRACTIVE"] = [value: ""]
            } else {
                base["@DEHUMENABLE"]   = [value: 1, constraints: [enumText: ["Off", "On"]]]
                base["@DEHUMSETPOINT"] = [value: 50, constraints: [lowerLimit: 35, upperLimit: 65]]
                base["@FANMODE"]       = [value: 0, constraints: [enumText: ["Auto", "On Continuous"]]]
            }
            base["@ALERTCOUNT"] = 0
            base["@SCHEDULESTATUS"] = "Following Schedule"
            def fields = base.keySet().findAll { it.toString().startsWith("@") }
            fields.each { f ->
                MANGLERS.eachWithIndex { mangle, i ->
                    def record = new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(base)) as Map
                    mangle(record, f)
                    try {
                        exercise(k, record, "${k.key} ${f} variant ${i}")
                    } catch (AssertionError e) {
                        failures << e.message
                    }
                }
            }
        }
        assert failures.isEmpty(), "${failures.size()} failures:\n" + failures.unique().take(40).join("\n")
    }
}
