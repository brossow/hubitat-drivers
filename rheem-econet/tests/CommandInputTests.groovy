/**
 * Commands arrive from the device page, dashboards, Rule Machine, webCoRE and Maker API,
 * with values in every shape: numbers as text, other capitalisation, stray spaces, none
 * at all, or one added to a command that takes none. A beta tester's Rule Machine action
 * sent resumeSchedule('resume') and it threw before the driver ran (community post #58).
 *
 * Every command, declared or implied by a capability, is called with each of those
 * shapes: none may throw. A value the driver can't read must be refused, never turned
 * into some default action.
 */
class CommandInputTests {
    static final List<Map> KINDS = SelectionTests.KINDS

    // Commands each capability brings, as Hubitat defines them. Apps and dashboard tiles
    // call these whether or not a driver declares them.
    static final Map CAPABILITY_COMMANDS = [
        "Thermostat"               : ["auto", "cool", "emergencyHeat", "fanAuto", "fanCirculate", "fanOn", "heat", "off",
                                      "setCoolingSetpoint", "setHeatingSetpoint", "setSchedule",
                                      "setThermostatFanMode", "setThermostatMode"],
        "ThermostatMode"           : ["auto", "cool", "emergencyHeat", "heat", "off", "setThermostatMode"],
        "ThermostatHeatingSetpoint": ["setHeatingSetpoint"],
        "Switch"                   : ["on", "off"],
        "Refresh"                  : ["refresh"],
        "Initialize"               : ["initialize"],
    ]
    // The Thermostat dashboard tile works with the water heater and calls these too
    static final List<String> THERMOSTAT_TILE = ["setCoolingSetpoint", "setThermostatFanMode", "fanAuto", "fanOn", "fanCirculate"]

    static final List<List> ODD_VALUES = [
        [], [null], [""], ["  "], ["x"], ["abc"], ["resume"], ["120"], ["120.5"], [120], [120.5d],
        ["Heat"], ["HEAT PUMP"], [" heat pump "], ["Away"], ["on"], ["true"], [true],
    ]

    static List<String> commandsOf(DriverBase d) {
        def names = d.meta.commands*.name as Set
        d.meta.capabilities.each { names.addAll(CAPABILITY_COMMANDS[it] ?: []) }
        if ("ThermostatMode" in d.meta.capabilities && !("Thermostat" in d.meta.capabilities)) names.addAll(THERMOSTAT_TILE)
        return names.sort()
    }

    void testNoCommandThrowsWhateverValueItGets() {
        def failures = []
        KINDS.each { k ->
            def commands = commandsOf(Fixtures.load(k.file))
            assert commands.size() > 8, k.file
            commands.each { c ->
                ODD_VALUES.each { args ->
                    def ctx = CommonTests.start(k, [:]) { it["@SCHEDULESTATUS"] = "Following Schedule" }
                    try {
                        ctx.d.exec(c, *args)
                    } catch (Throwable t) {
                        failures << "${k.file}: ${c}(${args.collect { it instanceof String ? "'${it}'" : it }.join(', ')}) threw " +
                                    "${t.class.simpleName}: ${t.message?.readLines()?.first()}"
                    }
                }
            }
        }
        assert failures.isEmpty(), "${failures.size()} failures:\n" + failures.take(40).join("\n")
    }

    void testNoArgumentCommandsIgnoreAValue() {
        KINDS.each { k ->
            def ctx = CommonTests.start(k, [:]) { it["@SCHEDULESTATUS"] = "Following Schedule" }
            ctx.d.exec("resumeSchedule", "resume")
            assert ctx.api.lastCommand() == ["@SCHEDULERESUME": "resume"], k.file
            ctx = CommonTests.start(k, [:])
            ctx.d.exec("heat", "x")
            assert ctx.api.published.size() == 1, k.file
        }
    }

    void testAwayModeReadsCommonSpellingsAndRefusesTheRest() {
        KINDS.each { k ->
            ["away", "Away", " AWAY ", "true", true, "1", "yes"].each { v ->
                def ctx = CommonTests.start(k, [:])
                ctx.d.exec("setAwayMode", v)
                assert ctx.api.lastCommand() == ["@AWAY": true], "${k.file} ${v}"
                assert ctx.d.current("awayMode") == "away", "${k.file} ${v}"
            }
            ["home", "Home", "false", false, "0", "no"].each { v ->
                def ctx = CommonTests.start(k, [:])
                ctx.d.exec("setAwayMode", v)
                assert ctx.api.lastCommand() == ["@AWAY": false], "${k.file} ${v}"
                assert ctx.d.current("awayMode") == "home", "${k.file} ${v}"
            }
            // Before 0.9.2 every one of these set the unit home
            [null, "", "x", "on", "off", "Heat"].each { v ->
                def ctx = CommonTests.start(k, [:])
                ctx.d.exec("setAwayMode", v)
                assert ctx.api.published.isEmpty(), "${k.file} ${v}"
                assert ctx.d.log.at("error").any { it.contains("not recognised") }, "${k.file} ${v}"
            }
        }
    }

    void testThermostatFanModeRefusesAnUnknownValue() {
        def k = KINDS.find { it.key == "thermostat" }
        // Before 0.9.2 any of these turned the fan on
        [null, "", "x", "Heat", "high"].each { v ->
            def ctx = CommonTests.start(k, [:])
            ctx.d.exec("setThermostatFanMode", v)
            assert ctx.api.published.isEmpty(), "${v}"
            assert ctx.d.log.at("error").any { it.contains("unknown fan mode") }, "${v}"
        }
        def ctx = CommonTests.start(k, [:])
        ctx.d.exec("setThermostatFanMode", " Auto ")
        assert ctx.api.lastCommand() == ["@FANSPEED": 0]
        assert ctx.d.current("thermostatFanMode") == "auto"
    }

    void testModeNamesIgnoreCaseAndSpaces() {
        def t = CommonTests.start(KINDS.find { it.key == "thermostat" }, [:])
        t.d.exec("setThermostatMode", " Heat ")
        assert t.api.published.size() == 1
        assert t.d.current("thermostatMode") == "heat"

        def w = CommonTests.start(KINDS.find { it.key == "waterHeater" }, [:])
        w.d.exec("setWaterHeaterMode", "Heat  Pump")
        assert w.api.published.size() == 1
        assert w.d.current("waterHeaterMode") == "heat pump"
        w.d.exec("setThermostatMode", "AUTO")
        assert w.api.published.size() == 2
    }

    void testASetpointThatIsNotANumberIsRefusedClearly() {
        KINDS.each { k ->
            [null, "", "abc", "seventy"].each { v ->
                def ctx = CommonTests.start(k, [:])
                ctx.d.exec("setHeatingSetpoint", v)
                assert ctx.api.published.isEmpty(), "${k.file} ${v}"
                assert ctx.d.log.at("error").any { it.contains("needs a number") }, "${k.file} ${v}"
                assert !ctx.d.log.at("error").any { it.contains("null°") }, k.file
            }
        }
    }

    void testWaterHeaterIgnoresTheThermostatTilesCoolingAndFanControls() {
        def ctx = CommonTests.start(KINDS.find { it.key == "waterHeater" }, [:])
        ["setCoolingSetpoint", "setThermostatFanMode", "fanAuto", "fanOn", "fanCirculate"].each { c ->
            ctx.d.exec(c, "auto")
        }
        assert ctx.api.published.isEmpty()
        assert ctx.d.log.at("warn").size() == 5
    }
}
