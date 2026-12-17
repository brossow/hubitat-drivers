# Changelog

## [0.1.0] - unreleased

First version.

- Local control over the heater's own UPnP interface; no Wemo cloud.
- Heater mode (Off, Frost Protect, High, Low, EcoSmart), Switch, and Thermostat (off and heat) with the heater's setpoint (40–85 °F, whole degrees).
- Room temperature, `thermostatOperatingState`, `timeRemaining`, `healthStatus`, `signalStrength`.
- Leaving Frost Protect puts back the setpoint in use before it.
- Auto-off timer: **Set Auto Off Timer** and **Cancel Auto Off Timer**.
- Live updates through UPnP event subscriptions, plus polling every 1–30 minutes.
- Finds the heater's port (49152–49155) when it moves.
- Off-hub tests (`tests/run.sh`), run by GitHub Actions.
