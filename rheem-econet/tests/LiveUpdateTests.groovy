import groovy.json.JsonOutput

/**
 * Optional live updates over MQTT, for both drivers: connecting and reconnecting,
 * merging partial updates into the last polled record, and keeping identifiers
 * out of the log.
 */
class LiveUpdateTests {
    static final List<Map> KINDS = SelectionTests.KINDS

    static Map start(Map kind, Map settings = [liveUpdates: true], Map unit = [:]) {
        def record = kind.make(unit)
        def ctx = Fixtures.connected(kind.file, Fixtures.account([record]), settings)
        ctx.d.exec("initialize")
        ctx.unit = record
        ctx.mqtt = ctx.d.interfaces.mqtt
        return ctx
    }

    static void send(Map ctx, Map update) {
        def payload = JsonOutput.toJson([device_name: ctx.unit.device_name, serial_number: ctx.unit.serial_number] + update)
        ctx.d.exec("parse", JsonOutput.toJson([topic: "user/ACCOUNT-PLACEHOLDER-0001/device/reported", payload: payload]))
    }

    void testOffByDefault() {
        KINDS.each { k ->
            def ctx = start(k, [:])
            assert ctx.mqtt.connects.isEmpty(), k.file
            assert ctx.d.current("liveUpdateStatus") == "off"
        }
    }

    void testConnectsLikeTheAppDoes() {
        KINDS.each { k ->
            def ctx = start(k)
            assert ctx.mqtt.connects.size() == 1, k.file
            def c = ctx.mqtt.connects[0]
            assert c.broker == "ssl://rheem.rheemconnect.com:1884"
            assert c.username == "TOKEN-PLACEHOLDER"
            assert c.password == "e2e699cb0bb0bbb88fc8858cb5a401"
            assert ctx.mqtt.subscriptions == ["user/ACCOUNT-PLACEHOLDER-0001/device/reported"]
            assert ctx.d.current("liveUpdateStatus") == "connected"
            assert ctx.d.log.at("info").count { it.contains("live updates connected") } == 1
            ctx.d.exec("fetchEquipment")
            assert ctx.mqtt.connects.size() == 1, "a poll doesn't reconnect a working connection"
        }
    }

    void testUpdatesApplyAsTheyArrive() {
        def t = start(KINDS[0])
        send(t, ["@HEATSETPOINT": 66, "@RUNNINGSTATUS": "Heating to 66 °", "@AWAY": true])
        assert t.d.current("heatingSetpoint") == 66
        assert t.d.current("thermostatOperatingState") == "heating"
        assert t.d.current("awayMode") == "away"
        assert t.d.current("coolingSetpoint") == 75, "fields the update doesn't carry keep their values"

        def w = start(KINDS[1])
        send(w, ["@SETPOINT": [value: 125], "@MODE": [value: 2, status: "HEAT PUMP"]])
        assert w.d.current("heatingSetpoint") == 125
        assert w.d.current("waterHeaterMode") == "heat pump"
    }

    void testOtherUnitsAndDialogsAreIgnored() {
        KINDS.each { k ->
            def ctx = start(k)
            def before = new LinkedHashMap(ctx.d.device.current)
            ctx.d.exec("parse", JsonOutput.toJson([topic: "t", payload: JsonOutput.toJson([device_name: "SOMEONE-ELSE", "@AWAY": true])]))
            send(ctx, [dialog: [message: "Continuing will end Away Event"]])
            ctx.d.exec("parse", JsonOutput.toJson([topic: "t", payload: "not json"]))
            assert ctx.d.device.current == before, k.file
        }
    }

    // A real thermostat, 2026-12-04: two presses a minute apart, and the live stream kept
    // resending the first override's end time while the poll and the app had the second
    void testLiveUpdateLeavesAnOverridesEndTimeToThePoll() {
        KINDS.each { k ->
            def ctx = start(k)
            ctx.unit["@SCHEDULESTATUS"] = "Schedule overridden\n Until 11:58 AM"
            ctx.d.exec("fetchEquipment")
            assert ctx.d.current("scheduleStatus") == "Schedule overridden until 11:58 AM", k.file
            send(ctx, ["@SCHEDULESTATUS": "Schedule overridden\n Until 11:57 AM"])
            assert ctx.d.current("scheduleStatus") == "Schedule overridden until 11:58 AM", k.file
            send(ctx, ["@SCHEDULESTATUS": "Following Schedule"])
            assert ctx.d.current("scheduleStatus") == "Following Schedule", "ending an override shows at once"
            send(ctx, ["@SCHEDULESTATUS": "Schedule overridden\n Until 01:15 PM"])
            assert ctx.d.current("scheduleStatus") == "Schedule overridden until 01:15 PM", "starting one does too"
            ctx.unit["@SCHEDULESTATUS"] = "Schedule overridden\n Until 01:16 PM"
            ctx.d.exec("fetchEquipment")
            assert ctx.d.current("scheduleStatus") == "Schedule overridden until 01:16 PM", "the poll sets the time"
        }
    }

    // A real thermostat, 2026-12-04: the connection stayed up and delivered nothing for
    // 40 minutes, and changes made in the Rheem app arrived only with the polls
    void testQuietConnectionIsReopenedWhenThePollFindsAMissedChange() {
        KINDS.each { k ->
            def ctx = start(k)
            ctx.d.advance(200_000)
            ctx.unit["@AWAY"] = true
            ctx.d.exec("fetchEquipment")
            assert ctx.d.runInsFor("liveQuietCheck").size() == 1, k.file
            assert ctx.mqtt.connects.size() == 1, "it waits in case the update is on its way"
            ctx.d.advance(15_000)
            ctx.d.fire("liveQuietCheck")
            assert ctx.mqtt.connects.size() == 2, k.file
            assert ctx.d.current("liveUpdateStatus") == "connected"
            assert ctx.d.log.at("info").count { it.contains("live updates had stopped arriving") } == 1
        }
    }

    void testLateLiveUpdateCancelsTheReconnect() {
        KINDS.each { k ->
            def ctx = start(k)
            ctx.d.advance(200_000)
            ctx.unit["@AWAY"] = true
            ctx.d.exec("fetchEquipment")
            ctx.d.advance(1_000)
            send(ctx, ["@AWAY": true])
            ctx.d.advance(14_000)
            ctx.d.fire("liveQuietCheck")
            assert ctx.mqtt.connects.size() == 1, k.file
        }
    }

    void testNoCheckWhenLiveUpdatesAreArrivingOrAlreadyHadTheChange() {
        KINDS.each { k ->
            def ctx = start(k)
            ctx.d.advance(60_000)
            ctx.unit["@AWAY"] = true
            ctx.d.exec("fetchEquipment")
            assert ctx.d.runInsFor("liveQuietCheck").isEmpty(), "heard from recently: " + k.file

            send(ctx, ["@AWAY": false])
            ctx.unit["@AWAY"] = false
            ctx.d.advance(600_000)
            ctx.d.exec("fetchEquipment")
            assert ctx.d.runInsFor("liveQuietCheck").isEmpty(), "live updates already had it: " + k.file

            ctx.d.advance(600_000)
            ctx.unit["@SCHEDULESTATUS"] = "Schedule overridden\n Until 01:16 PM"
            ctx.d.exec("fetchEquipment")
            assert ctx.d.runInsFor("liveQuietCheck").isEmpty(), "schedule status isn't watched: " + k.file
        }
    }

    void testWifiSignalComesWithLiveUpdates() {
        KINDS.each { k ->
            def ctx = start(k)
            assert ctx.d.current("wifiSignal") == null
            send(ctx, ["@SIGNAL": -58])
            assert ctx.d.current("wifiSignal") == -58, k.file
            assert ctx.d.eventsNamed("wifiSignal")[-1].unit == "dBm"
            send(ctx, ["@SIGNAL": [value: -61]])
            assert ctx.d.current("wifiSignal") == -61
        }
    }

    void testALiveUpdateConfirmsACommand() {
        KINDS.each { k ->
            def ctx = start(k)
            ctx.d.exec("setAwayMode", "away")
            assert ctx.d.state.expected
            send(ctx, ["@AWAY": true])
            assert !ctx.d.state.containsKey("expected"), k.file
        }
    }

    void testFailedConnectionRetriesWithBackoffAndOneWarning() {
        KINDS.each { k ->
            def ctx = Fixtures.connected(k.file, Fixtures.account([k.make([:])]), [liveUpdates: true])
            ctx.d.interfaces.mqtt.connectError = new IOException("Connection refused")
            ctx.d.exec("initialize")
            assert ctx.d.current("liveUpdateStatus") == "reconnecting", k.file
            assert ctx.d.runInsFor("liveConnect")*.seconds == [30L]
            ctx.d.fire("liveConnect")
            assert ctx.d.runInsFor("liveConnect")*.seconds == [60L]
            assert ctx.d.log.at("warn").count { it.contains("live updates disconnected") } == 1
            ctx.d.exec("fetchEquipment")
            assert ctx.d.runInsFor("liveConnect").size() == 1, "a poll doesn't jump the queue"
            ctx.d.interfaces.mqtt.connectError = null
            ctx.d.fire("liveConnect")
            assert ctx.d.current("liveUpdateStatus") == "connected"
            assert ctx.d.log.at("info").any { it.contains("live updates reconnected") }
        }
    }

    void testDroppedConnectionReconnects() {
        KINDS.each { k ->
            def ctx = start(k)
            ctx.mqtt.connected = false
            ctx.d.exec("mqttClientStatus", "Error: Connection lost: Connection reset")
            assert ctx.d.runInsFor("liveConnect")*.seconds == [30L], k.file
            ctx.d.fire("liveConnect")
            assert ctx.mqtt.connects.size() == 2
            // A drop nobody announced is noticed at the next poll
            ctx.mqtt.connected = false
            ctx.d.exec("fetchEquipment")
            assert ctx.mqtt.connects.size() == 3
        }
    }

    void testANewSessionTokenReconnects() {
        KINDS.each { k ->
            def ctx = start(k)
            ctx.api.token = "TOKEN-PLACEHOLDER-2"
            ctx.d.advance(3_600_000)
            ctx.api.pollStatus = 401
            ctx.api.pollFailTimes = 1
            ctx.d.exec("fetchEquipment")   // session expired → logs in again → polls
            assert ctx.mqtt.connects*.username == ["TOKEN-PLACEHOLDER", "TOKEN-PLACEHOLDER-2"], k.file
        }
    }

    void testTurningItOffDisconnects() {
        KINDS.each { k ->
            def ctx = start(k)
            ctx.d.settings.liveUpdates = false
            ctx.d.exec("updated")
            assert !ctx.mqtt.connected, k.file
            assert ctx.d.current("liveUpdateStatus") == "off"
            ctx.d.exec("mqttClientStatus", "Error: Connection lost")
            assert ctx.d.runInsFor("liveConnect").isEmpty()
        }
    }

    void testLiveUpdateLogsNoIdentifiers() {
        KINDS.each { k ->
            def ctx = start(k)
            send(ctx, ["@AWAY": true, "@CONFIG": [value: "echo ${ctx.unit.serial_number} ${ctx.unit.device_name}"]])
            send(ctx, [dialog: [message: "for ${ctx.unit.serial_number}"]])
            def all = ctx.d.log.all().join("\n")
            [ctx.unit.serial_number, ctx.unit.device_name, "ACCOUNT-PLACEHOLDER-0001", "TOKEN-PLACEHOLDER"].each {
                assert !all.contains(it), "${k.file}: ${it}"
            }
        }
    }

    void testALateDisconnectReportWhileConnectedIsIgnored() {
        KINDS.each { k ->
            def ctx = start(k)
            ctx.d.exec("mqttClientStatus", "Status: Disconnected")   // the old connection, after a reconnect
            assert ctx.d.runInsFor("liveConnect").isEmpty(), k.file
            assert ctx.d.current("liveUpdateStatus") == "connected"
            assert ctx.d.log.at("warn").isEmpty()
        }
    }

    // ---- resume schedule ------------------------------------------------------------------

    static Map withSchedule(Map kind, Map settings = [liveUpdates: true]) {
        def record = kind.make([:])
        record["@SCHEDULESTATUS"] = "Schedule overridden"
        def ctx = Fixtures.connected(kind.file, Fixtures.account([record]), settings)
        ctx.d.exec("initialize")
        ctx.unit = record
        ctx.mqtt = ctx.d.interfaces.mqtt
        return ctx
    }

    void testResumeScheduleSendsTheAppsCommand() {
        KINDS.each { k ->
            def ctx = withSchedule(k, [:])
            ctx.d.exec("resumeSchedule")
            assert ctx.api.lastCommand() == ["@SCHEDULERESUME": "resume"], k.file
            assert !ctx.d.state.containsKey("expected"), "an action, not a setting to check"
        }
    }

    void testResumeScheduleIgnoresAParameterFromRuleMachine() {
        KINDS.each { k ->
            def ctx = withSchedule(k, [:])
            ctx.d.exec("resumeSchedule", "resume")
            assert ctx.api.lastCommand() == ["@SCHEDULERESUME": "resume"], k.file
        }
    }

    void testResumeConfirmsTheCloudsDialogOnlyWhenItAskedForOne() {
        KINDS.each { k ->
            def ctx = withSchedule(k)
            def confirm = ["@SCHEDULERESUME": "resume", confirm: true]
            send(ctx, [dialog: [message: confirm]])   // nobody asked: not accepted
            assert ctx.api.published.isEmpty(), k.file
            ctx.d.exec("resumeSchedule")
            send(ctx, [dialog: [message: confirm, title: "Continuing will end Away Event"]])
            assert ctx.api.published.size() == 2
            assert ctx.api.lastCommand() == confirm
            send(ctx, [dialog: [message: confirm]])   // once only
            assert ctx.api.published.size() == 2
        }
    }

    void testAResumeDialogArrivingLateIsNotAccepted() {
        KINDS.each { k ->
            def ctx = withSchedule(k)
            ctx.d.exec("resumeSchedule")
            ctx.d.advance(120_000)
            send(ctx, [dialog: [message: ["@SCHEDULERESUME": "resume"]]])
            assert ctx.api.published.size() == 1, k.file
        }
    }

    void testNoScheduleNothingToResume() {
        KINDS.each { k ->
            def ctx = start(k, [:])
            ctx.d.exec("resumeSchedule")
            assert ctx.api.published.isEmpty(), k.file
            assert ctx.d.log.at("error").any { it.contains("nothing to resume") }
        }
    }
}
