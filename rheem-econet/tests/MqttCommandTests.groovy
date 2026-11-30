/**
 * Commands over MQTT (0.5.1). On 2026-11-30 Rheem started refusing the REST
 * publish bridge with 403 for every command; MQTT, which the Rheem app and
 * pyeconet use, kept working. The REST bridge is now only the fallback.
 */
class MqttCommandTests {
    static final List<String> FILES = ["EcoNetThermostat.groovy", "EcoNetWaterHeater.groovy"]

    static Map start(String file) {
        def unit = file.contains("Thermostat") ? Fixtures.thermostat() : Fixtures.waterHeater()
        def ctx = Fixtures.connected(file, Fixtures.account([unit]))
        ctx.d.exec("initialize")
        return ctx
    }

    void testCommandsGoOverMqttAsTheAppDoes() {
        FILES.each { f ->
            def ctx = start(f)
            def mqtt = ctx.d.interfaces.mqtt
            ctx.d.exec("setAwayMode", "away")
            assert mqtt.connects.size() == 1
            assert mqtt.connects[0].broker == "ssl://rheem.rheemconnect.com:1884"
            assert mqtt.connects[0].username == "TOKEN-PLACEHOLDER"
            assert mqtt.connects[0].password == ctx.d.SYSTEM_KEY
            assert ctx.api.published.size() == 1
            assert ctx.api.published[0].via == "mqtt"
            assert ctx.api.published[0].topic == "user/ACCOUNT-PLACEHOLDER-0001/device/desired"
            assert ctx.api.published[0].payload.device_name
            assert ctx.api.published[0].payload.serial_number
            assert ctx.api.lastCommand() == ["@AWAY": true]
            assert ctx.api.restPublished.isEmpty()
            assert !ctx.d.requests.any { it.uri.toString().contains("/publish") }
            assert ctx.d.current("awayMode") == "away"
        }
    }

    // What every user hit with 0.5.0: the REST bridge answers 403 to everything
    void testRestBridge403DoesNotMatterWhenMqttWorks() {
        FILES.each { f ->
            def ctx = start(f)
            ctx.api.publishStatus = 403
            ctx.d.exec("setAwayMode", "away")
            assert ctx.d.current("awayMode") == "away"
            assert ctx.d.log.at("error").isEmpty()
        }
    }

    void testConnectionIsReusedThenClosedWhenIdle() {
        FILES.each { f ->
            def ctx = start(f)
            def mqtt = ctx.d.interfaces.mqtt
            ctx.d.exec("setAwayMode", "away")
            ctx.d.exec("setAwayMode", "home")
            assert mqtt.connects.size() == 1
            assert ctx.api.published.size() == 2
            assert ctx.d.runInsFor("mqttIdleDisconnect")*.seconds.every { it == 60L }
            ctx.d.fire("mqttIdleDisconnect")
            assert !mqtt.connected
            ctx.d.exec("setAwayMode", "away")
            assert mqtt.connects.size() == 2
        }
    }

    void testNewSessionTokenMeansNewConnection() {
        FILES.each { f ->
            def ctx = start(f)
            def mqtt = ctx.d.interfaces.mqtt
            ctx.d.exec("setAwayMode", "away")
            ctx.d.state.userToken = "TOKEN-AFTER-RELOGIN"
            ctx.d.exec("setAwayMode", "home")
            assert mqtt.connects*.username == ["TOKEN-PLACEHOLDER", "TOKEN-AFTER-RELOGIN"]
            assert mqtt.disconnects == 1
        }
    }

    void testFallsBackToRestWhenMqttCannotConnect() {
        FILES.each { f ->
            def ctx = start(f)
            ctx.d.interfaces.mqtt.connectError = new Exception("Unable to connect to server (32103)")
            ctx.d.exec("setAwayMode", "away")
            assert ctx.api.restPublished.size() == 1
            assert ctx.api.lastCommand() == ["@AWAY": true]
            assert ctx.d.current("awayMode") == "away"
            assert ctx.d.log.at("error").isEmpty()
        }
    }

    void testPublishFailureClosesTheConnection() {
        FILES.each { f ->
            def ctx = start(f)
            def mqtt = ctx.d.interfaces.mqtt
            mqtt.publishError = new Exception("Client is not connected (32104)")
            ctx.api.publishStatus = 403
            ctx.d.exec("setAwayMode", "away")
            assert !mqtt.connected
            assert ctx.d.state.mqttTokenHash == null
            assert ctx.d.current("awayMode") == "home"
            mqtt.publishError = null
            ctx.d.exec("setAwayMode", "away")
            assert ctx.d.current("awayMode") == "away"
        }
    }

    void testSavingPreferencesClosesTheConnection() {
        FILES.each { f ->
            def ctx = start(f)
            def mqtt = ctx.d.interfaces.mqtt
            ctx.d.exec("setAwayMode", "away")
            assert mqtt.connected
            ctx.d.exec("updated")
            assert !mqtt.connected
        }
    }

    void testHubCallbacksExist() {
        FILES.each { f ->
            def ctx = start(f)
            ctx.d.exec("mqttClientStatus", "Status: Connection succeeded")
            ctx.d.exec("mqttClientStatus", "Error: Connection lost: Connection lost")
            ctx.d.exec("parse", groovy.json.JsonOutput.toJson([topic: "user/x/device/reported", payload: "not json"]))
            assert ctx.d.log.at("error").isEmpty()
        }
    }

    void testTokenNeverReachesTheLogsOrState() {
        FILES.each { f ->
            def ctx = start(f)
            ctx.d.interfaces.mqtt.connectError = new Exception("Not authorized to connect (5)")
            ctx.api.publishStatus = 403
            ctx.d.exec("setAwayMode", "away")
            ctx.d.interfaces.mqtt.connectError = null
            ctx.d.exec("setAwayMode", "away")
            assert !ctx.d.log.all().any { it.contains("TOKEN-PLACEHOLDER") }
            def stateText = groovy.json.JsonOutput.toJson(ctx.d.state.findAll { it.key != "userToken" })
            assert !stateText.contains("TOKEN-PLACEHOLDER")
        }
    }

    // ---- with live updates on (1.0): one connection per device, shared ----

    static Map startLive(String file) {
        def unit = file.contains("Thermostat") ? Fixtures.thermostat() : Fixtures.waterHeater()
        def ctx = Fixtures.connected(file, Fixtures.account([unit]), [liveUpdates: true])
        ctx.d.exec("initialize")
        return ctx
    }

    void testCommandsUseTheLiveConnection() {
        FILES.each { f ->
            def ctx = startLive(f)
            def mqtt = ctx.d.interfaces.mqtt
            assert mqtt.connects.size() == 1
            ctx.d.exec("setAwayMode", "away")
            ctx.d.exec("setAwayMode", "home")
            assert mqtt.connects.size() == 1
            assert mqtt.subscriptions.size() == 1
            assert ctx.api.published*.via == ["mqtt", "mqtt"]
            assert ctx.d.runInsFor("mqttIdleDisconnect").isEmpty()
        }
    }

    void testIdleDisconnectNeverDropsTheLiveConnection() {
        FILES.each { f ->
            def ctx = startLive(f)
            ctx.d.exec("mqttIdleDisconnect")
            assert ctx.d.interfaces.mqtt.connected
            assert ctx.d.current("liveUpdateStatus") == "connected"
        }
    }

    void testCommandReconnectsADroppedLiveConnectionWithItsSubscription() {
        FILES.each { f ->
            def ctx = startLive(f)
            def mqtt = ctx.d.interfaces.mqtt
            mqtt.connected = false
            ctx.d.exec("mqttClientStatus", "Error: Connection lost: Connection lost")
            assert ctx.d.runInsFor("liveConnect").size() == 1
            ctx.d.exec("setAwayMode", "away")
            assert mqtt.connected
            assert mqtt.connects.size() == 2
            assert mqtt.subscriptions.size() == 2
            assert ctx.api.published[-1].via == "mqtt"
            assert ctx.d.runInsFor("liveConnect").isEmpty()   // the pending retry would drop it again
        }
    }

    void testLiveConnectionDownFallsBackToRest() {
        FILES.each { f ->
            def ctx = startLive(f)
            def mqtt = ctx.d.interfaces.mqtt
            mqtt.connected = false
            mqtt.connectError = new Exception("Unable to connect to server (32103)")
            ctx.d.exec("setAwayMode", "away")
            assert ctx.api.restPublished.size() == 1
            assert ctx.d.current("awayMode") == "away"
        }
    }

    void testNewTokenReconnectsTheLiveConnection() {
        FILES.each { f ->
            def ctx = startLive(f)
            def mqtt = ctx.d.interfaces.mqtt
            ctx.d.state.userToken = "TOKEN-AFTER-RELOGIN"
            ctx.d.exec("setAwayMode", "away")
            assert mqtt.connects*.username == ["TOKEN-PLACEHOLDER", "TOKEN-AFTER-RELOGIN"]
            assert mqtt.subscriptions.size() == 2
        }
    }
}
