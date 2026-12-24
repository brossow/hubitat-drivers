# Changelog

## [0.2.0] - 2026-12-24

- **Schedules stored in the heater.** A schedule made in the Wemo app is kept in the heater, which goes on running it with the app gone and without Hubitat. The new `storedSchedules` attribute shows any the heater holds, and the log warns when it finds one.
- **Delete Stored Schedule** removes one by name, or all of them.
- **Set Stored Schedule** makes or changes one: start, end, mode, setpoint and days. It always ends in Frost Protect, never a real off, and the setpoint stays under your room limit.
- After each change the driver reads the schedules back, and says so if the heater didn't do what it was asked.

## [0.1.1] - 2026-12-23

- **Live updates come back after the heater forgets the hub.** The heater drops the hub's subscription when it restarts, or when the hub is away for more than half an hour. The driver didn't recognize the heater's refusal, so it kept renewing a dead subscription, and changes made at the heater showed up only at the regular check. It now subscribes again.
- With live updates working again, switching the heater to Frost Protect with its own buttons no longer gets logged as coming back from a power cut or restart.
- The driver now handles one thing at a time, so a reply from the heater can't undo a change the driver just saved (Initialize couldn't clear the dead subscription because of this).

## [0.1.0] - 2026-12-18

First version.

- Local control over the heater's own UPnP interface; no Wemo cloud.
- Heater mode (Off, Frost Protect, High, Low, EcoSmart), Switch, and Thermostat (off and heat) with the heater's setpoint (60–85 °F in heating modes, whole degrees; Frost Protect holds 40 °F).
- Room temperature, `thermostatOperatingState`, `timeRemaining`, `healthStatus`, `signalStrength`, and `runMode` (on while the heater is in continuous Run).
- Room temperature is smoothed: a change of 1–2 °F is shown once it has held for 5 minutes, a bigger one at once. Overheat protection and `thermostatOperatingState` use every reading.
- Leaving Frost Protect puts back the setpoint in use before it.
- **Off keeps the heater reachable.** A heater that's really off turns off its Wi-Fi until someone presses its power button, so Off means Frost Protect unless *Really off* is chosen and confirmed under **What Off does** in Preferences.
- Auto-off timer run by the hub (**Set Auto Off Timer**, **Cancel Auto Off Timer**). It ends in the same Off and never uses the heater's own timer, which always ends in a real off. A timer set on the heater's buttons is shown in `heaterTimer` (and `timeRemaining`) and warned about; the heater ignores remote cancels, so it has to be cancelled at the heater.
- Commands the heater misses while it's unreachable are kept and applied when it's back, the latest of each kind winning; a timer that ends during an outage still gets its Off.
- `resumedInFrostProtect` and a log warning when the heater comes back from an outage or restart in Frost Protect after it had been heating. The driver leaves it there, and a missed heating command isn't applied then either.
- Overheat protection, with a room limit you choose (**Highest room temperature allowed**, default 87 °F): the setpoint is kept 2 °F under the limit; over the limit the driver lowers the setpoint, then switches to Frost Protect, then raises an emergency (`overheatProtection`). A real off in an emergency only with **Emergency off** on and confirmed.
- A heater set to °C gets its setpoints in °C.
- Live updates through UPnP event subscriptions (the device's network ID is the heater's IP address in hex), plus polling every 1–30 minutes.
- Finds the heater's port (49152–49155) when it moves. Commands are sent a second apart, and a dropped request is tried once more before it counts as a failure.
- Setpoints under 60 °F in a heating mode are raised to 60 °F with a warning, because the heater won't take them. Overheat protection goes straight to Frost Protect when the setpoint is already at 60 °F.
- Live updates are renewed at every regular check, so they come back within one check after the heater restarts.
- The README warns that after a power cut the heater needs its power button, its Wi-Fi turned back on and a new setpoint before it heats again.
- Off-hub tests (`tests/run.sh`), run by GitHub Actions.
