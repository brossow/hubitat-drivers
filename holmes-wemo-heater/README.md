# Holmes Wemo Heater — Hubitat Driver

Local control of Holmes space heaters with built-in Wemo, such as the HRH7404. The hub talks straight to the heater on your network. No Belkin or Wemo cloud and no Wemo app are involved.

Belkin ended Wemo support on January 31, 2026, so the Wemo app no longer works with these heaters. The heater's own network interface still does, and this driver uses it.

Holmes and Wemo are trademarks of their owners. This driver isn't made or endorsed by them.

## Read this first: Off means off-line

**When one of these heaters turns off, its Wi-Fi turns off too.** It seems to run a cool-down of about a minute first, and it still answers on the network during that time. Then it shuts down completely, Wi-Fi included. After that nothing on the network can reach it, and only the power button on the heater turns it back on. That happens however it's switched off: from its own buttons, when its own timer runs out, or by a remote command.

So this driver doesn't turn the heater fully off unless you've told it to, and nothing on the device's Commands tab can do it by default:

- **By default, Off puts the heater in Frost Protect.** It stays on Wi-Fi and only heats if the room drops below 40 °F (4 °C). The device shows `switch` off and `thermostatMode` off, so dashboards, rules and voice assistants treat it as off.
- **To have Off really turn the heater off**, choose *Really off* under **What Off does** in Preferences, save, then tick the confirmation that appears and save again. Only do this if someone will always be around to press the power button.
- **The auto-off timer runs on the hub**, not in the heater, and when it ends it does what Off does. The heater's own timer always ends in a real off, so the driver never sets it. If someone sets it with the heater's buttons, the driver logs a warning and shows it in `heaterTimer`, so a rule can alert you.

The driver can't do anything about a power cut (see [After a power cut](#after-a-power-cut)) or someone pressing the heater's power button. If the heater stops answering after being seen off, the log says the power button is needed.

## What it does

- Heater mode: **Off**, **Frost Protect**, **High**, **Low** or **EcoSmart**
- Setpoint and room temperature, as a Hubitat thermostat (off and heat), so it works with dashboards, Rule Machine, Thermostat Scheduler and voice assistants
- On/off switch, with Off that keeps the heater reachable (see above)
- Auto-off timer, run by the hub: set it, see the minutes left, cancel it
- Live updates: the heater tells the hub about changes as they happen, including ones made with the buttons on the heater
- Schedules stored in the heater itself, such as ones left over from the Wemo app: see them, delete them, or set one
- Overheat protection: a room-temperature limit you choose, enforced in stages
- Online/offline status, and Wi-Fi signal strength

## Before you start

- **The heater has to be on your Wi-Fi already.** If it isn't (it's new, or it was reset), see [Getting a heater onto Wi-Fi](#getting-a-heater-onto-wi-fi-without-the-wemo-app) below.
- **Give it a fixed IP address.** Set a DHCP reservation for the heater in your router. The driver finds the heater by its address.
- **The hub must be able to reach it.** If the hub and heater are on different VLANs or subnets, allow:
  - hub → heater, TCP 49152–49155 (control)
  - heater → hub, TCP 39501 (live updates; without this, the driver still works by checking every few minutes)

## Installation

**Hubitat Package Manager:** search for *Holmes Wemo Heater*, install it, then do steps 2 and 3 below.

**Manually:**

1. In Hubitat, go to **Drivers Code → New Driver → Import**, paste this URL, then **Import** and **Save**:
   `https://raw.githubusercontent.com/brossow/hubitat-drivers/main/holmes-wemo-heater/holmes-wemo-heater.groovy`
2. Go to **Devices → Add Device → Add device manually**. Give it a name and choose **Holmes Wemo Heater** as the type.
3. In the device's **Preferences**, enter the heater's IP address and click **Save Preferences**.

Within a few seconds the device should show the heater's mode, setpoint and temperature, and `healthStatus` should be `online`.

When you save the IP address, the driver changes the device's **Device Network Id** to that address in hex (for example, 192.168.1.50 becomes `C0A80132`). That's how the hub knows which device a live update from the heater belongs to. It doesn't use the MAC address, because the one the heater reports is one off from the one it uses on Wi-Fi. Don't create two devices for the same heater: the second one can't take the same network ID, and it won't get live updates. Give the heater a fixed IP address (a DHCP reservation in your router) so it doesn't move.

## Attributes

| Attribute | Values | Notes |
|---|---|---|
| `heaterMode` | off, frostProtect, high, low, ecoSmart | The heater's own mode names |
| `switch` | on, off | Off when the heater is off, and also in Frost Protect unless Off is set to *Really off* |
| `thermostatMode` | off, heat | Same as `switch`: off or heat |
| `heatingSetpoint`, `thermostatSetpoint` | number | Whole degrees |
| `temperature` | number | Room temperature from the heater's own sensor, in whole degrees. While the heater holds a setpoint the reading flips back and forth every minute or two, often by 2 °F, so a change of 1–2 °F is shown once it has held for 5 minutes; a change of 3 °F or more is shown at once. `thermostatOperatingState` and overheat protection use every reading. |
| `thermostatOperatingState` | heating, idle | Heating when the heater is on and the room is below the setpoint. The heater doesn't report whether its element is running, so this follows its thermostat's logic. |
| `runMode` | on, off | On while the heater is in continuous Run (its panel pressed past 85 °F, where `heatingSetpoint` reads 85). Setting a setpoint ends Run. |
| `heaterTimer` | minutes | Left on a timer set with the heater's own buttons, which ends in a real off. 0 when none is running. See [The auto-off timer](#the-auto-off-timer). |
| `timeRemaining` | minutes | Until an auto-off timer ends: the driver's, or one set on the heater's buttons, whichever is sooner. 0 when none is running. |
| `healthStatus` | online, offline | Offline after two checks in a row get no answer |
| `overheatProtection` | normal, setpointLowered, frostProtect, emergency | Which stage of [overheat protection](#overheat-protection) is in effect |
| `resumedInFrostProtect` | true, false | True when the heater came back from an outage or restart in Frost Protect after it had been heating. A power cut shows as `healthStatus` offline instead. See [When the heater comes back](#when-the-heater-comes-back). |
| `signalStrength` | 0–100 | Wi-Fi signal as the heater reports it; checked every 30 minutes |
| `supportedThermostatModes`, `supportedThermostatFanModes`, `thermostatFanMode` | | Fixed values the Thermostat capability expects |
| `storedSchedules` | text | Schedules kept in the heater itself, which run even without Hubitat; `none` when there are none. Checked every 30 minutes. See [Schedules stored in the heater](#schedules-stored-in-the-heater). |
| `driverVersion` | | This driver's version |

The device's **Data** section also shows the heater's firmware, model, brand and the name it was given in the Wemo app.

## Commands

| Command | What it does |
|---|---|
| **On** / **Heat** | Turns the heater on in the mode chosen in Preferences (by default, the last heating mode used) |
| **Off** | Frost Protect by default; a real off only if you've chosen and confirmed that in Preferences. See [Read this first](#read-this-first-off-means-off-line). |
| **Set Heater Mode** | Frost Protect, High, Low or EcoSmart. There's no Off here on purpose: **Off** is the only way to switch off, so the one safeguard covers everything. (A rule that sends `off` to this command gets the same treatment as **Off**.) |
| **Set Heating Setpoint** | 60–85 °F (about 16–29 °C), whole degrees, and no higher than 2 °F below your room limit. The heater won't take a heating setpoint under 60 °F; for less heat, use Off (Frost Protect holds 40 °F). Values outside the range are clamped, with a warning in the log. |
| **Set Thermostat Mode** | off or heat. Other thermostat modes log a warning and do nothing. |
| **Set Auto Off Timer** | After 1–1440 minutes, does what Off does. If the heater is off or in Frost Protect, it's turned on first. |
| **Cancel Auto Off Timer** | Cancels the driver's timer. A timer set on the heater's own buttons can only be cancelled there. |
| **Set Stored Schedule** | Makes or changes a schedule in the heater itself. **It runs even without Hubitat.** See [Schedules stored in the heater](#schedules-stored-in-the-heater). |
| **Delete Stored Schedule** | Deletes a schedule from the heater, by name, or `all` |
| **Refresh** | Reads everything again |

### Why there are cooling and fan commands

The Commands tab also lists cooling, fan and schedule commands: Set Cooling Setpoint, Cool, Auto, Emergency Heat, Fan On, Fan Circulate, Fan Auto, Set Thermostat Fan Mode and Set Schedule. This heater can't do any of them. They log a warning and change nothing. The exceptions are Fan Auto and fan mode auto, which are accepted quietly because auto already describes the heater's fan, so rules that send them don't fill the log.

They're there because the driver uses Hubitat's Thermostat capability. That's what lets the heater show up as a thermostat: on a Dashboard thermostat tile, in Rule Machine's thermostat actions, and in other apps that look for thermostats. Hubitat lists every command a capability defines, and a driver can't hide or remove any of them. The only way to get rid of the extra commands would be to drop the Thermostat capability, and the heater would then lose all of that.

### Frost Protect

Frost Protect keeps the room at 40 °F (4 °C). The heater sets this itself, and it leaves the setpoint at 40 °F when you switch back to a heating mode. When the driver switches the heater out of Frost Protect, it puts back the setpoint you were using before.

A setpoint sent while the heater is in Frost Protect is saved for later and used when the heater goes back to a heating mode.

### Schedules: set heat mode, not just the setpoint

While the heater is off (or in Frost Protect, when that's what Off means), a new setpoint is saved but doesn't make it heat. A schedule that only changes the setpoint, such as "70 °F at 4 PM", won't warm the room if the heater is off at the time. Have the schedule (Thermostat Scheduler, a rule) set the mode to heat or turn the switch on too.

### Schedules stored in the heater

**These run in the heater, even without Hubitat.** The heater turns itself on and off by its own clock, every week, whether or not the hub is running. Hubitat's rules and modes can't stop one from starting. Only deleting it does.

**Is your heater turning itself on?** A schedule made in the Wemo app is stored in the heater, and it keeps running now that the app is gone. Look at `storedSchedules` on the device page. If it lists one you don't want, run **Delete Stored Schedule** with its name, or `all`.

**For most schedules, use Hubitat instead** (Rule Machine, Thermostat Scheduler). Those can take the mode, who's home or a window sensor into account, and you can pause them. A stored schedule makes sense only if the heater should keep to it with no hub.

To make or change one, use **Set Stored Schedule**:

- **Start** and **End**: such as `21:30` or `9:30 PM`. An end earlier than the start means the next day.
- **Mode** and **Setpoint**: the setpoint is kept 2 °F under your room limit, like any other. If you lower the limit later, the driver corrects the setpoint when the schedule starts, but only while the hub can reach the heater.
- **Days**: such as `mon,tue,fri`, `weekdays` or `weekends`. Blank means every day.
- **Name**: blank means *Heat*. Using the name of a stored schedule replaces that schedule.

Good to know:

- At the end time the heater goes to Frost Protect, never a real off, so it stays on Wi-Fi.
- The end time switches the heater to Frost Protect even if you turned the heat on yourself in the meantime.
- Leave a few minutes between schedules. If one starts just as another ends, the second doesn't heat (we tested this on a real heater). The log warns when two overlap or touch.
- The heater sets its clock from the internet and keeps its own time zone from when it was set up. Check that a new schedule starts when it should, and check again when daylight saving time changes.
- After a power cut the heater doesn't heat until someone restarts it by hand (see [After a power cut](#after-a-power-cut)), schedule or not.
- After every change the driver reads the schedules back from the heater. If the heater didn't take the change, the log says so. A change the heater misses isn't sent later, so do it again.

### EcoSmart

In EcoSmart the heater chooses between High and Low itself to hold the setpoint.

### The auto-off timer

The timer runs on the hub, keeps going through Save Preferences and hub restarts, and counts down in `timeRemaining` once a minute. When it ends it does what Off does, so by default the heater goes to Frost Protect and stays reachable.

The heater has its own timer too, but when that runs out the heater turns fully off and drops off Wi-Fi. The driver never sets it. If someone sets it with the heater's buttons, the driver shows its minutes in `heaterTimer` (and in `timeRemaining`, if it ends first) and logs a warning. The heater accepts remote requests to cancel the timer but ignores them; changing the mode doesn't clear it either, and switching to Frost Protect doesn't stop the power-off when it runs out. Cancel it at the heater.

To hear about it right away, use a rule: *when heaterTimer is greater than 0, send me a notification*.

## Overheat protection

Set **Highest room temperature allowed** in Preferences. If you leave it blank, it's 87 °F (30.5 °C), which leaves the heater's own 85 °F maximum setpoint alone. The driver works in stages, each only if the one before didn't work:

| Stage | When | What the driver does | `overheatProtection` |
|---|---|---|---|
| Always | | Keeps the setpoint at least 2 °F below the limit, whoever sets it: a command, the heater's buttons or a toddler. A higher setpoint is set back down, and the log says so and how to allow higher. To go higher for a while, raise the limit in Preferences, then lower it again afterwards. There's deliberately no override from the heater's buttons: pressing up twice is just what a toddler does. | normal |
| 1 | The room goes over the limit while the heater is heating | Lowers the setpoint 2 °F more and leaves the mode alone, so the heater keeps heating normally. Once the room is back at or under the limit, this stage ends; the setpoint stays lowered until someone raises it. If the setpoint is already at the heater's lowest (60 °F), it goes straight to stage 2. | setpointLowered |
| 2 | Still over the limit 30 minutes after stage 1, or the third time over the limit in 24 hours | Switches to Frost Protect, and leaves it there until someone turns heat back on (a command, a rule, or the heater's buttons). | frostProtect |
| 3 | In Frost Protect from stage 2, the room is still climbing: 3 °F over the limit, or still over it an hour later | Raises an emergency (a loud log warning). Turns the heater fully off only if **Emergency off** is on and confirmed. | emergency |

Stages 1–3 raise a log warning, and `overheatProtection` changes, so a rule can notify you. For example: *when overheatProtection becomes emergency, send me a notification.*

**Emergency off** is off by default. Turning it on shows a confirmation that must be ticked too, because a heater that's fully off is unreachable until someone presses its power button. Without it, an emergency only raises the alert.

What overheat protection can't do:

- **It relies on the heater's own temperature sensor.** If that's what's broken, the driver can't tell. For an independent check, use a separate room sensor and a rule: *if the room is above X, turn the heater off and notify me.*
- **It only works while the hub can reach the heater.** The heater's built-in overheat and tip-over switches are the real protection.
- **The weather can set it off.** On a hot day, a heater left in a heating mode can reach stages 1 and 2, which is harmless. If Emergency off is on, it could also reach stage 3 and turn the heater fully off. A heater that's off, or in Frost Protect because you chose it, never starts the stages.
- **A limit under 62 °F can't be kept 2 °F below.** The heater's lowest heating setpoint is 60 °F, so heating modes hold 60 °F and the log warns when you save. If the room goes over the limit, the driver switches to Frost Protect.
- **The heater's continuous Run** (pressing the temperature up past 85 °F on its panel) counts as a setpoint above any limit. The driver sets it back to the capped setpoint, which takes the heater out of Run.

## When the heater comes back

### Commands it missed

If the heater can't be reached when a command is sent (its Wi-Fi dropped, or the hub's network is down), the driver keeps the command and sends it once the heater answers again. If several commands are missed, the latest of each kind wins: a schedule's 4 PM *heat* followed by an 11 PM *off* means the heater gets *off*. This includes the auto-off timer: if it ends while the heater is unreachable, the heater still gets its Off when it's back.

Missed commands are kept however long the heater is away. While it's unreachable, the heater carries on in whatever mode it was in, with its own thermostat working as usual. The log says when a command is kept and when it's applied.

### After a power cut

**Don't count on this heater for freeze protection.** After a power cut (or being unplugged), it comes back with power but doesn't heat and isn't on the network. Someone has to be at the heater to get it going again:

1. Press its power button.
2. Turn its Wi-Fi back on.
3. Set the temperature. It starts up in continuous Run, the highest setting. If you've set a **Highest room temperature allowed**, the driver sets it back to the capped setpoint as soon as it can reach the heater.

Until then the driver shows `healthStatus` **offline**. To hear about a power cut, use a rule: *when healthStatus becomes offline, send me a notification*.

### Back in Frost Protect

A restart that doesn't cut its power (a firmware glitch, say) can leave the heater in Frost Protect. The room then only gets heated if it drops below 40 °F.

The driver doesn't switch it back to heating by itself, because it can't tell a power cut from someone unplugging the heater on purpose. It does tell you: `resumedInFrostProtect` becomes `true`, and the log has a warning. A heating command missed during the outage isn't applied in that case either.

If you're counting on a warm room, use a rule. For example: *when resumedInFrostProtect becomes true, send me a notification* or *turn the heater on*. `resumedInFrostProtect` goes back to `false` once the heater leaves Frost Protect.

The driver notices a restart when the heater was unreachable for at least one check, or when the heater has forgotten the hub's live-updates subscription (checked at every regular check). Once live updates are known to work, it also notices when Frost Protect turns up in a check with no live update about it. A restart shows up within one check interval (5 minutes by default), and live updates resume then too.

## Preferences

| Preference | Default | |
|---|---|---|
| Heater IP address | | Required |
| Highest room temperature allowed | 87 °F (30.5 °C) | See [Overheat protection](#overheat-protection). In your hub's units. |
| Emergency off | off | Needs a second save with the confirmation ticked. Turning it off clears the confirmation. |
| What Off does | Frost Protect | *Really off* needs a second save with the confirmation ticked. Switching back to Frost Protect clears the confirmation. |
| Port | blank | Leave blank. The heater listens on one of ports 49152–49155 (usually 49153) and can move after it restarts. The driver finds it. |
| Switching on (or heat mode) uses | The last heating mode used | Or always High, Low or EcoSmart |
| Check the heater every | 5 minutes | 1–30 minutes. Live updates arrive between checks. |
| Live updates | on | Turn off if your network blocks heater → hub traffic |
| Debug logging | off | Turns itself off after 30 minutes |
| Description text logging | on | |

## Getting a heater onto Wi-Fi without the Wemo app

Setting up a heater needs only your local network, not Belkin's servers, but with the Wemo app gone you need another tool. The open-source Python library [pywemo](https://pypi.org/project/pywemo/) can do it. **We haven't tried this on a heater**, so treat it as a starting point, and please report back in the community thread if you do.

Only do this for a heater that isn't on your Wi-Fi yet, or that you've already reset. A heater that's working doesn't need it.

1. Put the heater in setup mode. A new or reset heater broadcasts its own Wi-Fi network, named something like `Wemo.Heater.XXX`. To reset one, see its manual.
2. On a computer with Python 3 and OpenSSL installed, run `pip install pywemo`.
3. Join the heater's Wi-Fi network from that computer. The heater is then at `10.22.22.1`.
4. Run:

   ```python
   import pywemo
   url = pywemo.setup_url_for_address("10.22.22.1")
   heater = pywemo.discovery.device_from_description(url)
   heater.setup(ssid="YourNetwork", password="YourPassword")
   ```

5. The heater leaves its setup network and joins yours. Find its new address in your router, reserve it, and enter it in the driver.

Notes from pywemo's documentation: the password must be for a WPA2 (AES) network, and not every Wemo device is supported. If it fails, pywemo's GitHub issues are the place to look.

## Troubleshooting

- **`healthStatus` is offline after the heater was off.** That's expected: a heater that's off turns off its Wi-Fi. Press its power button. It comes back in the mode and setpoint it had.
- **`healthStatus` is offline.** Check that the heater is plugged in and on Wi-Fi, that its IP address hasn't changed, and that the hub can reach it (see [Before you start](#before-you-start)). A request the heater drops is tried once more before it counts, and the driver moves to another port only when the current one is closed.
- **Changes made on the heater take a few minutes to show up.** Live updates aren't arriving. Check that the heater can reach the hub on TCP 39501, and that the device's Device Network Id (shown under **Device Information** on the device page) is the heater's IP address in hex (8 characters). Polling keeps everything correct in the meantime.
- **The heater turns itself on.** It may have a schedule stored in it. See [Schedules stored in the heater](#schedules-stored-in-the-heater).
- **The setpoint jumped to 40 °F.** The heater was put into Frost Protect, maybe from its buttons. See [Frost Protect](#frost-protect).

## Tests

`tests/run.sh` runs off-hub tests with Groovy 2.4 (the version the hub runs). It needs only Java 8 or later. GitHub Actions runs it on every push that touches this folder.

## License

Copyright 2026 brossow. Licensed under the [Apache License 2.0](LICENSE).
