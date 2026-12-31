/**
 * Behaviour both drivers share beyond login and selection: attributes every EcoNet
 * unit may report, the once-a-session field log, and checking that a command
 * actually took effect.
 */
class CommonTests {

    // How a real thermostat reported an override (2026-12-03), line break and all
    void testScheduleStatusArrivesOnOneLine() {
        KINDS.each { k ->
            def ctx = start(k, [:]) { it["@SCHEDULESTATUS"] = "Schedule overridden\n Until 02:13 AM" }
            assert ctx.d.current("scheduleStatus") == "Schedule overridden until 02:13 AM", k.toString()
        }
    }

    static final List<Map> KINDS = SelectionTests.KINDS

    static Map start(Map kind, Map unit = [:], Closure tweak = null) {
        def record = kind.make(unit)
        if (tweak) tweak(record)
        def ctx = Fixtures.connected(kind.file, Fixtures.account([record]))
        ctx.d.exec("initialize")
        ctx.unit = record
        return ctx
    }

    void testAlertCountAndScheduleStatus() {
        KINDS.each { k ->
            def ctx = start(k, [:]) { it["@ALERTCOUNT"] = 2; it["@SCHEDULESTATUS"] = "Schedule overridden" }
            assert ctx.d.current("alertCount") == 2, k.file
            assert ctx.d.current("scheduleStatus") == "Schedule overridden"
            ctx.unit["@SCHEDULESTATUS"] = ""
            ctx.d.exec("fetchEquipment")
            assert ctx.d.current("scheduleStatus") == "none", "an empty event would be dropped"

            def plain = start(k)
            assert plain.d.eventsNamed("alertCount").isEmpty()
            assert plain.d.eventsNamed("scheduleStatus").isEmpty()
        }
    }

    void testEveryFieldLoggedOnceForBothDrivers() {
        KINDS.each { k ->
            def ctx = start(k)
            def debug = ctx.d.log.at("debug")
            assert debug.count { it.contains("Fields reported:") } == 1, k.file
            assert debug.any { it.contains("Field @MODE = ") }
            assert !debug.any { it.contains("Field @NAME") }
        }
    }

    // ---- did the command take effect? ----------------------------------------------------

    void testACommandTheUnitIgnoresIsReportedAndUndone() {
        KINDS.each { k ->
            def ctx = start(k)
            ctx.d.exec("setAwayMode", "away")
            assert ctx.d.current("awayMode") == "away", "shown straight away"
            ctx.d.advance(5_000)
            ctx.d.fire("fetchEquipment")   // the confirming poll: too soon to call
            assert ctx.d.log.at("warn").isEmpty(), k.file
            assert ctx.d.current("awayMode") == "home"
            assert ctx.d.runInsFor("fetchEquipment")*.seconds == [60L], "looks again later"
            ctx.d.advance(60_000)
            ctx.d.fire("fetchEquipment")
            def warns = ctx.d.log.at("warn")
            assert warns.size() == 1
            assert warns[0].contains("didn't take the change to away mode") && warns[0].contains("65 seconds later")
            assert !ctx.d.state.containsKey("expected")
        }
    }

    void testACommandTheUnitAppliesIsQuiet() {
        KINDS.each { k ->
            def ctx = start(k)
            ctx.api.applyCommands = true
            ctx.d.exec("setAwayMode", "away")
            ctx.d.advance(5_000)
            ctx.d.fire("fetchEquipment")
            assert ctx.d.current("awayMode") == "away", k.file
            assert !ctx.d.state.containsKey("expected")
            assert ctx.d.runInsFor("fetchEquipment").isEmpty(), "nothing left to check"
            assert ctx.d.log.at("warn").isEmpty()
        }
    }

    void testASlowUnitGetsTimeBeforeAWarning() {
        KINDS.each { k ->
            def ctx = start(k)
            ctx.d.exec("setAwayMode", "away")
            ctx.d.advance(5_000)
            ctx.d.fire("fetchEquipment")
            ctx.api.apply([location_id: "LOCATION-PLACEHOLDER-0001", "@AWAY": true])   // arrives late
            ctx.d.advance(60_000)
            ctx.d.fire("fetchEquipment")
            assert ctx.d.log.at("warn").isEmpty(), k.file
            assert ctx.d.current("awayMode") == "away"
        }
    }

    void testMultiFieldCommandsNameWhatDidntApply() {
        def ctx = ThermostatTests.start([mode: "Auto", heat: 68, cool: 70])
        ctx.d.exec("setHeatingSetpoint", 70)   // also raises cooling to keep the deadband
        assert ctx.api.lastCommand() == ["@HEATSETPOINT": 70, "@COOLSETPOINT": 72]
        ctx.d.advance(70_000)
        ctx.d.exec("fetchEquipment")
        assert ctx.d.log.at("warn").any { it.contains("heating setpoint and cooling setpoint") }
    }

    void testUnreadableDataIsReportedAsSuchNotAsANetworkFailure() {
        KINDS.each { k ->
            def ctx = start(k)
            def before = new LinkedHashMap(ctx.d.device.current)
            ctx.d.log.clear()
            ctx.api.locations = [[name: "Home", equiptments: "garbage"]]
            ctx.d.exec("fetchEquipment")
            ctx.d.exec("fetchEquipment")
            def errors = ctx.d.log.at("error")
            assert errors.size() == 1, "${k.file}: once, not every poll"
            assert errors[0].contains("couldn't read this") && errors[0].contains("Please report this")
            assert !ctx.d.log.all().any { it.contains("couldn't reach EcoNet") }
            assert ctx.d.device.current == before, "last readings kept"
        }
    }
}
