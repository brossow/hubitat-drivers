# Changelog

## [0.1.0] - unreleased

First version.

- Local control over the heater's own UPnP interface; no Wemo cloud.
- Heater mode (Off, Frost Protect, High, Low, EcoSmart), Switch, and Thermostat (off and heat) with the heater's setpoint (40–85 °F, whole degrees).
- Room temperature, `thermostatOperatingState`, `timeRemaining`, `healthStatus`, `signalStrength`.
- Leaving Frost Protect puts back the setpoint in use before it.
- **Off keeps the heater reachable.** A heater that's really off turns off its Wi-Fi until someone presses its power button, so Off means Frost Protect unless *Really off* is chosen and confirmed under **What Off does** in Preferences.
- Auto-off timer run by the hub (**Set Auto Off Timer**, **Cancel Auto Off Timer**). It ends in the same Off and never uses the heater's own timer, which always ends in a real off. A timer set on the heater's buttons is shown in `timeRemaining` and warned about.
- Live updates through UPnP event subscriptions, plus polling every 1–30 minutes.
- Finds the heater's port (49152–49155) when it moves.
- Off-hub tests (`tests/run.sh`), run by GitHub Actions.
