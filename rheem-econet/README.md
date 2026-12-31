# Rheem EcoNet — Hubitat Drivers

Hubitat Elevation drivers for Rheem EcoNet thermostats and water heaters, inspired by the [Home Assistant pyeconet integration](https://github.com/home-assistant/core/tree/dev/homeassistant/components/econet). Uses the ClearBlade cloud REST API for polling and MQTT for commands.

## Drivers

| Driver | File |
|---|---|
| EcoNet Thermostat | [`EcoNetThermostat.groovy`](EcoNetThermostat.groovy) |
| EcoNet Water Heater | [`EcoNetWaterHeater.groovy`](EcoNetWaterHeater.groovy) |

Each driver is self-contained — no parent app required.

### What's been tested on real hardware

| | Status |
|---|---|
| Thermostat: cool, heat, auto (heating and cooling), fan only, idle | Verified |
| Thermostat: several thermostats on one account | Verified by a community user |
| Thermostat: zoned systems | Not yet tested — reports welcome |
| Water heater: heat pump Gen 4 and Gen 5 (modes, setpoint, on/off) | Verified by community users |
| Commands over MQTT (new in 0.5.1) | Verified on a thermostat, and on a Gen 5 heat pump water heater by a community user |
| Away mode (reworked in 1.0) | Verified on a thermostat. Not yet confirmed on a water heater — reports welcome |
| Water heater: hot water level | Verified on a Gen 5 heat pump unit (the Gen 4 doesn't report it) |
| Water heater: Product Health (new in 0.5.0) | Verified on a Gen 5 heat pump unit (the Gen 4 doesn't report it) |
| Water heater: energy use (new in 0.5.0) | Verified against the app on a Gen 5 heat pump unit; also reported by a Gen 4 |
| Water heater: water use (new in 0.5.0) | Not yet confirmed — the Gen 5 heat pump unit doesn't report it |
| Water heater: gas, tankless and electric-only units | Not yet tested — reports welcome |
| New in 1.0, thermostat: live updates (commands over the live connection, reconnects), alert count, schedule status, Resume Schedule, the check that a setting took, dehumidifier / screen lock / beep readings | Verified on a thermostat |
| New in 1.0, water heater: live updates, and Resume Schedule ending a vacation started from Hubitat | Verified by a community user on a Gen 5 heat pump unit |
| New in 1.0, water heater: demand response, gas energy in kBTU | Not yet tested on hardware — reports welcome |

---

## Installation

Two things to know before you start, because both surprise people:

- **There is no app to install.** This package is two standalone drivers. Nothing appears under Apps, and nothing scans your account and creates devices for you — you add a device yourself and tell it which driver to use.
- **You are never prompted for your EcoNet login.** There's no popup and no sign-in screen. Your email and password are settings you type into the device's own **Preferences** tab after the device exists (step 3 below). Until you do that, the device sits there with no data and a `?` for its status — which is what a missing login looks like.

### 1. Install the driver code

**Via HPM:** search for **Rheem EcoNet** in Hubitat Package Manager and install it. That's this step done — skip to step 2.

**Manually:**

1. In Hubitat, go to **Drivers Code → New Driver**
2. Click **Import**, paste this URL, click **Import**, then **Save**:
   `https://raw.githubusercontent.com/brossow/hubitat-drivers/main/rheem-econet/EcoNetThermostat.groovy`
3. If you also want the water heater driver, repeat with:
   `https://raw.githubusercontent.com/brossow/hubitat-drivers/main/rheem-econet/EcoNetWaterHeater.groovy`

To update a manually installed driver later, open it under **Drivers Code** and click **Import** — the URL is already filled in.

Installing the driver code doesn't create anything you can see under Devices yet. It only makes the driver available to choose in the next step.

### 2. Create the device

1. Go to **Devices → Add Device**
2. Choose **Virtual**
3. From the device type list, select **Rheem EcoNet Thermostat** (or **Rheem EcoNet Water Heater**) and click **Next**
4. Give the device a name — something like `EcoNet - Upstairs` — and click **Next**
5. Pick a room and click **Next**, or click **Skip** if you'd rather not assign one

The device now exists. Click **View device details** to open it.

### 3. Enter your EcoNet credentials

This is the step people miss, and nothing prompts you for it.

1. On the device page, click the **Preferences** tab
2. Enter your **EcoNet Email** and **EcoNet Password** — the same ones you use in the Rheem EcoNet mobile app
3. Leave **Thermostat serial number** blank for now
4. Click **Save Preferences**

The driver logs in immediately and fills in temperature, mode and the rest within a few seconds. If nothing appears, open the **Logs** tab — a bad email or password is reported there, and it's the first place to look.

That gives you one Hubitat device controlling one physical unit. If your EcoNet account has more than one, read the next section.

---

## If you have more than one thermostat or water heater

**One Hubitat device controls one physical unit.** Two thermostats on your account means two Hubitat devices — there's no discovery step that creates them all at once, and the first device you create doesn't get "all of them."

Once a device has polled successfully, it lists everything on your account under **State Variables** — on the device's **Commands** tab, not Preferences — one unit per row:

```
thermostat0    Upstairs — aa-bb-cc-dd-ee-ff-11-22-33
thermostat1    Downstairs — aa-bb-cc-dd-ee-ff-44-55-66
```

Set up your **first** device exactly as in Installation above, leaving the serial blank, and let it connect. Then:

1. Repeat installation steps **2 and 3** to create another Hubitat device using the **same driver**, with the same email and password.
2. Copy the serial number of the unit you want that device to control, out of its row above.
3. Paste it into that device's **Thermostat serial number** (or **Water heater serial number**) preference and click **Save Preferences**.
4. **Go back to your first device and set its serial too**, using the row for the other unit.

The format doesn't matter — `aa-bb-cc-dd-ee-ff-11-22-33`, `AA:BB:CC:DD:EE:FF:11:22:33`, and `aabbccddeeff112233` are all accepted, as is the whole row pasted in with the name still attached.

Step 4 matters, and it's easy to skip. **When there's more than one unit on the account, no device fills in its own serial.** The driver won't guess which one you meant and write that guess into your configuration, so until you set a serial every device falls back to the *first* unit — meaning two devices both controlling the same thermostat, which looks exactly like the second device being broken. Each one logs a warning saying so. Set the serial on every device and they'll sort themselves out.

(If you only have one unit on your account, none of this applies — the driver fills the serial in for you on first connection and there's nothing to do.)

### Why the serial and not the name

Names change, and EcoNet's default name for every unit is often just `Thermostat`, so they're frequently not unique to begin with. A name that stops matching can't fail safely — it just quietly stops selecting, and something else takes over. Serials don't move.

The driver only selects by serial. If you enter a name, it tells you so in the log and points you at the right serial.

### When selection fails, nothing gets controlled

If the serial you entered doesn't match anything, or matches more than one unit, the driver **logs an error and controls nothing** rather than falling back to a guess. A device that shows no data is a device you'll go look at; a device quietly running the wrong thermostat is not. Check the **Logs** tab — the error says exactly what went wrong.

The one exception is a unit that is on the account but reporting an error to EcoNet, which usually means it's offline. The driver recognises that it's still your unit, sets `online` to `false`, logs one warning, and picks up again by itself when the unit recovers. Nothing needs changing.

### Zoned systems

Zones are discovered along with their parent thermostat and get their own rows. A zone that doesn't report a serial number of its own is identified by its internal device id instead, which works the same way — copy the row's identifier into the preference. Several thermostats on one account have been confirmed working; zones specifically have not been tested on real hardware yet, so reports are welcome.

### Upgrading from 0.1.x

Earlier versions selected a unit with a **Thermostat index** preference. That setting is gone. The first time the new driver connects it reads whatever index you had, pins the device to that unit's serial number, and deletes the old setting — so a device carries on controlling exactly what it did before, and there is nothing for you to do. You'll see a line in the log confirming it.

---

## Thermostat

### Features
- Reads current temperature, heat/cool setpoints, HVAC mode, fan speed, and humidity
- Sets mode, setpoints, and fan speed/mode over MQTT, as the Rheem app does
- Enforces device deadband in auto mode (sends both setpoints in one command)
- Reports operating state (`cooling` / `heating` / `fan only` / `idle`) from the unit's own running status, so it's correct in auto mode too
- `fanOnly()` command, so dashboards and Rule Machine can reach fan-only mode (the standard `Thermostat` mode list has no entry for it)
- [Away mode](#away-mode) (`awayMode` attribute + `setAwayMode()` command)
- Dehumidifier setpoint, on units with a dehumidifier (`setDehumidifierSetpoint()`)
- Alert count and schedule status, as the Rheem app shows them
- Optional [live updates](#live-updates-experimental): changes show up as they happen instead of at the next poll
- Configurable poll interval; automatic token re-auth on expiry
- Failed logins back off (2 minutes, doubling up to an hour) rather than retrying on every poll; rejected credentials wait the full hour. `refresh()` respects the wait too, so a rule that refreshes on a timer can't keep retrying a wrong password — Save Preferences to retry immediately
- Supports multiple thermostats on one account, selected by serial number

### Supported HVAC Modes
`heat` · `cool` · `auto` · `fan only` · `emergency heat` · `off`

### Supported Fan Speeds
`auto` · `low` · `medium` · `high` · `max`

Only the speeds your unit offers will work. Units with `Med.Lo` and `Med.Hi` report both as `medium`; on a unit without a plain `Medium`, setting `medium` picks `Med.Lo`.

### Capabilities
`Thermostat` · `TemperatureMeasurement` · `Refresh` · `Initialize`

`TemperatureMeasurement` is declared alongside `Thermostat` on purpose: without it the hub's home page can't classify the device and shows it as an unknown type with no controls.

### Attributes worth knowing

Besides the standard `Thermostat` attributes:

| Attribute | Values | Description |
|---|---|---|
| `thermostatOperatingState` | `heating` / `cooling` / `fan only` / `idle` | What the system is doing right now, read from the unit's running status — so it's right in auto mode too |
| `thermostatSetpoint` | number | The heating setpoint in heat mode, the cooling setpoint in cool mode, and in auto the midpoint of the two (a half rounds up) |
| `thermostatFanMode` | `auto` / `circulate` | Any running fan setting reads as `circulate`, including after `fanOn()`, because that is all the unit reports back |
| `fanSpeed` | `auto` / `low` / `medium` / `high` / `max` | The unit's own fan speed |
| `humidity` | % | Indoor relative humidity. A plain attribute rather than the humidity capability, which would make Hubitat file the device as a multisensor |
| `awayMode` | `away` / `home` | See [Away mode](#away-mode) |
| `online` | `true` / `false` | Whether EcoNet can reach the unit |
| `runningState` | text | The unit's raw running status, for troubleshooting. Its wording comes from Rheem's firmware and may change — build rules on `thermostatOperatingState` instead |
| `dehumidifier` | `enabled` / `disabled` | Only on units with a dehumidifier |
| `dehumidifierSetpoint` | % | Target humidity for the dehumidifier. Only on units with one |
| `screenLock` | `locked` / `unlocked` | Whether the thermostat's own screen is locked. Only on units that report it |
| `beep` | `enabled` / `disabled` | The thermostat's key-press beep. Only on units that report it |
| `alertCount` | number | How many alerts the Rheem app is showing. The alert text itself isn't available from Rheem's API |
| `scheduleStatus` | text | The unit's own schedule, e.g. `Following Schedule` or `Schedule overridden until 02:13 AM` (Rheem's wording, so match on `overridden` rather than the whole text); `none` if it has no schedule. Only on units that report it |
| `wifiSignal` | dBm | The unit's Wi-Fi signal. Only with live updates on, because Rheem sends it no other way |
| `liveUpdateStatus` | `connected` / `reconnecting` / `off` | See [Live updates](#live-updates-experimental) |

`resumeSchedule()` does what the app's **Resume** button does: it ends a manual override and puts the unit back on its own schedule. Ending an Away event this way needs live updates on, because Rheem asks for confirmation over that connection.

In auto mode the thermostat itself decides when to start heating or cooling, and it can wait for a bigger gap from the setpoint than it does in heat or cool mode.

### Preferences

| Setting | Description |
|---|---|
| EcoNet Email | Your Rheem EcoNet account email |
| EcoNet Password | Your Rheem EcoNet account password |
| Thermostat Serial Number | Which thermostat this device controls. Filled in automatically on first connect; set it yourself to choose a different one, copying from the `thermostat0` / `thermostat1` / … state variables on the Commands tab. |
| Poll Interval | How often to refresh state from the cloud (default: 5 minutes) |
| Temperature Unit | °F or °C for reported temperatures and setpoints. A new device starts with your hub's own scale. The API always works in Fahrenheit; the driver converts both ways. |
| Live Updates | Off by default. See [Live updates](#live-updates-experimental) |
| Enable Debug Logging | Logs detailed info to the Hubitat log (auto-disables after 30 minutes) |

---

## Water Heater

### Features
- Reads setpoint, operating mode, running state, and hot water tank level
- Reads Product Health, as the Rheem app shows it: leak sensor, shut-off valve, tank (element) health and compressor health — on units that have them
- Reports energy and water use from the Rheem app's Usage Report: today so far, and the last 24 hours like the app's 24 Hrs. view. Today's energy is also reported as the standard `EnergyMeter` attribute, `energy`
- Shows when your utility is adjusting the heater (demand response), plus the alert count and schedule status the app shows
- Optional [live updates](#live-updates-experimental): changes show up as they happen instead of at the next poll
- Sets temperature, mode, and away mode
- `Switch` capability maps to water heater on/off (restores last active mode when turned on). Vacation mode counts as off
- `ThermostatMode` capability exposes `heat` / `auto` / `emergency heat` / `off` for Rule Machine compatibility
- Handles all three EcoNet control styles: `@MODE` only, `@ENABLED` only, or both
- Mode list is read dynamically from the device — never hardcoded
- Correctly resolves the firmware's dual-mode `ELECTRICGAS` entry based on device type (gas vs. electric)
- Celsius/Fahrenheit selectable in preferences
- Configurable poll interval; automatic token re-auth on expiry
- Failed logins back off (2 minutes, doubling up to an hour) rather than retrying on every poll; rejected credentials wait the full hour. `refresh()` respects the wait too — Save Preferences to retry immediately

### Supported Modes
`off` · `electric` · `energy saving` · `heat pump` · `high demand` · `gas` · `performance` · `vacation`

Not all modes are available on every device — the `supportedWaterHeaterModes` attribute reflects what the device actually reports. The **Set Water Heater Mode** dropdown always lists every mode above, because Hubitat fixes a command's options for the whole driver and can't narrow them per device. Choosing a mode your heater doesn't offer does nothing to the heater; the driver refuses it and logs an error naming the modes it does offer.

**Vacation is easy to start and harder to end.** Setting `vacation` starts an Away event on the heater. While it runs, the heater ignores mode, on/off and away changes (the setpoint still goes through), and the driver logs a warning when you send one. To end it, use **Resume Schedule** with live updates on, or end it in the Rheem app. Some heaters report a vacation as `awayMode` away with their mode unchanged, rather than as `vacation`.

### Capabilities
`Switch` · `ThermostatHeatingSetpoint` · `ThermostatOperatingState` · `ThermostatMode` · `EnergyMeter` · `Refresh` · `Initialize`

### Custom Attributes

| Attribute | Values | Description |
|---|---|---|
| `waterHeaterMode` | string | Current operating mode |
| `supportedWaterHeaterModes` | JSON array | Modes supported by this device (called `supportedModes` before 0.4.0) |
| `thermostatMode` | `heat` / `auto` / `emergency heat` / `off` | RM-compatible mode derived from water heater mode. There is no cooling mode: `cool()` logs a warning and does nothing |
| `supportedThermostatModes` | JSON array | RM thermostat modes available on this device |
| `hotWaterLevel` | 0 / 33 / 66 / 100 | Tank hot water availability |
| `awayMode` | `away` / `home` | See [Away mode](#away-mode) |
| `online` | `true` / `false` | Device connectivity |
| `energyToday` | kWh, or kBTU on gas heaters | Energy used today so far, in the unit the app shows. Starts again at midnight |
| `energy` | kWh | Today's energy as the standard `EnergyMeter` attribute, which energy apps and integrations look for. Always kWh, so on a gas heater it's `energyToday` converted |
| `energyLast24Hours` | kWh, or kBTU on gas heaters | Energy used in the last 24 hours, like the app's 24 Hrs. view |
| `waterUsageToday` | gallons | Hot water used today so far. Starts again at midnight |
| `waterUsageLast24Hours` | gallons | Hot water used in the last 24 hours |
| `leakSensor` | `connected` / `not connected` | Leak sensor |
| `shutoffValve` | `open` / `closed` | Shut-off valve position |
| `tankHealth` | % | Shown as **Element Health** in the app on heat pump units |
| `compressorHealth` | % | Compressor health — heat pump units only |
| `tankHealthStatus` | text | The app's wording under the bar, e.g. "Element operating normally" |
| `compressorHealthStatus` | text | e.g. "Compressor life is normal" — heat pump units only |
| `demandResponse` | `active` / `inactive` | Whether your utility is adjusting the heater right now (a load-control event). Only on units that report it |
| `alertCount` | number | How many alerts the Rheem app is showing. The alert text itself isn't available from Rheem's API |
| `scheduleStatus` | text | The heater's own schedule, e.g. `Following Schedule` or `Schedule overridden until 02:13 AM` (Rheem's wording, so match on `overridden` rather than the whole text); `none` if it has no schedule |
| `wifiSignal` | dBm | Only with live updates on, because Rheem sends it no other way |
| `liveUpdateStatus` | `connected` / `reconnecting` / `off` | See [Live updates](#live-updates-experimental) |

`resumeSchedule()` does what the app's **Resume** button does: it ends a manual override, away or vacation included, and puts the heater back on its own schedule. Ending an Away event this way needs live updates on, because Rheem asks for confirmation over that connection. In Rule Machine, it's a custom action with no parameter.

**On a dashboard**, use the **Thermostat** template to change the setpoint: its up and down buttons call `setHeatingSetpoint`. An Attribute tile only displays the value. A community user confirmed this on a Gen 5 heat pump heater; the tile also shows fields that don't apply to a water heater, which you can hide with the dashboard's CSS.

The usage figures come from the app's Usage Report and are read at five past every hour, since the report changes about that often. Water use is reported where the heater measures it.

The Product Health and usage attributes only appear if your heater reports them. A unit with no leak sensor or shut-off valve won't show those attributes at all.

### Preferences

| Setting | Description |
|---|---|
| EcoNet Email | Your Rheem EcoNet account email |
| EcoNet Password | Your Rheem EcoNet account password |
| Water Heater Serial Number | Which water heater this device controls. Filled in automatically on first connect; set it yourself to choose a different one, copying from the `waterHeater0` / `waterHeater1` / … state variables on the Commands tab. |
| Temperature Unit | `F` or `C`. A new device starts with your hub's own scale. |
| Poll Interval | How often to refresh state from the cloud (default: 5 minutes) |
| Live Updates | Off by default. See [Live updates](#live-updates-experimental) |
| Enable Debug Logging | Logs detailed info to the Hubitat log (auto-disables after 30 minutes) |

---

## Live updates (experimental)

Normally the driver checks EcoNet on the poll interval, so a change made at the thermostat or in the Rheem app can take up to that long to show in Hubitat. Turn on **Live updates** in a device's preferences and it also listens on the same live connection the Rheem app uses, so changes arrive within a second or two. It's the only way Rheem sends the unit's Wi-Fi signal, too.

- Polling carries on as before. It's still how the driver finds its unit, reads energy use, and catches up if the live connection drops, so you can lengthen the poll interval but shouldn't turn it off.
- `liveUpdateStatus` shows whether the connection is up. If it drops, the driver logs one warning, keeps retrying (from 30 seconds, backing off to 15 minutes), and logs a line when it's back.
- A connection can also go quiet without dropping: still shown as `connected`, but nothing arrives. When a poll finds a setting changed that live updates never delivered, the driver reopens the connection and logs a line. So with a long poll interval it can take that long to notice.
- Each device makes its own connection.

It's marked experimental because it depends on Hubitat's MQTT client and Rheem's broker behaving over long periods, which hasn't been tested widely yet.

## Away mode

In EcoNet, home and away belong to the **location**, not to one unit: it's the "I'm Home" / "I'm Away" switch in the Rheem app. `setAwayMode()` changes that same switch, so setting it on one Hubitat device affects the EcoNet equipment at that location, and the other devices' `awayMode` follows. You only need to send it to one of them.

On a thermostat, going away also moves the setpoints to the away temperatures set in the Rheem app, and coming home puts it back on its schedule.

Before 1.0, `setAwayMode()` showed `away` for a few seconds and then went back to `home`, because the driver sent the change to the unit and Rheem ignored it.

## When a setting doesn't take

Rheem accepting a command only means it reached Rheem's cloud. Most units then apply it within seconds, but some ignore some settings. The device shows your change straight away; if the unit still reports the old setting about a minute later, the driver puts the device back to what the unit actually reports and logs one warning naming the setting.

## Notes

- **Stable names**: since 1.0, attribute, command and preference names stay as they are, so rules and dashboards built on them keep working. Renaming or removing one would mean a 2.0. New ones may still be added.
- **Cloud-dependent**: All communication goes through Rheem's ClearBlade cloud API. Local control is not possible.
- **Commands**: Sent over MQTT (TLS, port 1884 on `rheem.rheemconnect.com`), the way the Rheem mobile app and Home Assistant send them. With [live updates](#live-updates-experimental) on, commands use that connection. Otherwise the driver opens one on the first command and closes it after a minute without one. Versions before 0.5.1 sent commands through ClearBlade's REST messaging endpoint instead; since late November 2026 Rheem refuses that with **403 Forbidden**, so if commands fail with that error, update to 0.5.1 or later. The REST endpoint is still tried if the MQTT connection can't be made.
- **Setpoints are whole °F**: EcoNet takes setpoints in whole degrees Fahrenheit, so the driver rounds what it's given toward the change you asked for. A dashboard thermostat tile steps by 0.5° by default; each press still moves the setpoint a whole degree, so the tile shows 0.5 and then jumps to the next whole degree. To make the buttons match the heater and the Rheem app, set the increment to 1 at the bottom of the tile's settings. If the hub's **Temp Scale** (Settings → Hub Details) and the driver's **Temperature unit** differ, the device page's Commands tab shows the wrong unit and step when **Show common commands first** is on (°C and 0.5 on a Celsius hub, °F and 1 on Fahrenheit). Hubitat takes those from the hub, not the driver, so keep the two the same. The value itself is still read in the driver's unit.
- **Command values**: commands accept values the way Rule Machine, webCoRE, dashboards and Maker API send them. Mode and fan names ignore capitalisation and extra spaces (`Heat Pump` works as well as `heat pump`), numbers can arrive as text, and a value added to a command that takes none, such as `resumeSchedule` in a Rule Machine custom action, is ignored. `setAwayMode` takes `away` or `home` (`true` / `false` also work). A value the driver can't use, such as a setpoint that isn't a number or an unknown mode, is refused with an error in the log naming it; nothing is sent to the unit. Before 1.0, any away value other than exactly `away` set the unit home, and any fan mode other than exactly `auto` turned the fan on.
- **Brief outages are normal**: EcoNet occasionally times out, and a hub's DNS can blip. The driver keeps the last readings and tries again at the next poll. A run of failed polls logs one warning when it starts and one line when it's reaching EcoNet again; it's logged as an error only if it lasts half an hour.
- **Multiple devices**: One Hubitat device controls one physical unit — see [If you have more than one thermostat or water heater](#if-you-have-more-than-one-thermostat-or-water-heater) above.

## Making your own numbers

These drivers report what your thermostat or water heater tells Rheem, and they control what Rheem lets them control. They don't add numbers of their own that the driver can't check, such as estimates that depend on your tank size or your electric rate. You know those details better than the driver does. A hub variable and a short rule in Rule Machine (or webCoRE) will usually give you exactly what you want, labelled the way you like.

A few ideas:

- **Estimated hot water in gallons.** Set a variable to `hotWaterLevel`, then multiply it by your tank size and divide by 100. On a 50-gallon tank that gives 0, 16.5, 33 or 50. Read it as "at least this much", because the heater reports the level in only four steps.
- **What the water heater costs to run.** Multiply `energyLast24Hours` by your electric rate per kWh. Run the rule just before midnight with `energyToday` instead, and you get a daily cost you can log or keep a running total of.
- **Low hot water warning.** Send a notification when `hotWaterLevel` drops to 33 or 0. Restricting the rule to the morning helps if you shower at a set time.
- **Thermostat falling behind.** Send a notification when `temperature` stays more than a few degrees below `heatingSetpoint` for an hour. That can point to a furnace problem before the house gets cold.

If you build one you like, share it in the [community thread](https://community.hubitat.com/t/drivers-rheem-econet-thermostat-water-heater/163127) so others can use it too.

## Asking for help

Post in the [community thread](https://community.hubitat.com/t/drivers-rheem-econet-thermostat-water-heater/163127). It helps to include:

- the driver version — on the device page, under **Data**, as `driverVersion` (after an update it changes at the next poll)
- a few minutes of the device's log with **Enable debug logging** on

Logs are safe to paste publicly: since 0.4.0 they show only the last four characters of serial numbers and account ids, and never your full email address. (Don't paste the **State Variables** or **Preferences** — those hold the full serial number, because that's where you copy it from.)

## Contributing

See [DEVELOPING.md](DEVELOPING.md) — the drivers share code that is edited in one place and copied into both files by a build script, and there are off-hub tests.

## Credits

Inspired by the [Home Assistant EcoNet integration](https://github.com/home-assistant/core/tree/dev/homeassistant/components/econet) and the [pyeconet library](https://github.com/w1ll1am23/pyeconet) by [@w1ll1am23](https://github.com/w1ll1am23).

<sub>If this driver is useful to you, [donations](https://www.paypal.me/brossow) are welcome but never expected.</sub>
