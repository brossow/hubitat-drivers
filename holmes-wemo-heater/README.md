# Holmes Wemo Heater — Hubitat Driver

Local control of Holmes space heaters with built-in Wemo, such as the HRH7404. The hub talks straight to the heater on your network. No Belkin or Wemo cloud and no Wemo app are involved.

Belkin ended Wemo support on January 31, 2026, so the Wemo app no longer works with these heaters. The heater's own network interface still does, and this driver uses it.

Holmes and Wemo are trademarks of their owners. This driver isn't made or endorsed by them.

## What it does

- Heater mode: **Off**, **Frost Protect**, **High**, **Low** or **EcoSmart**
- Setpoint and room temperature, as a Hubitat thermostat (off and heat), so it works with dashboards, Rule Machine, Thermostat Scheduler and voice assistants
- On/off switch
- Auto-off timer: set it, see the minutes left, cancel it
- Live updates: the heater tells the hub about changes as they happen, including ones made with the buttons on the heater
- Online/offline status, and Wi-Fi signal strength

## Before you start

- **The heater has to be on your Wi-Fi already.** If it isn't (it's new, or it was reset), see [Getting a heater onto Wi-Fi](#getting-a-heater-onto-wi-fi-without-the-wemo-app) below.
- **Give it a fixed IP address.** Set a DHCP reservation for the heater in your router. The driver finds the heater by its address.
- **The hub must be able to reach it.** If the hub and heater are on different VLANs or subnets, allow:
  - hub → heater, TCP 49152–49155 (control)
  - heater → hub, TCP 39501 (live updates; without this, the driver still works by checking every few minutes)

## Installation

**Hubitat Package Manager:** not listed yet. It will be once the driver is released; until then, install it manually.

**Manually:**

1. In Hubitat, go to **Drivers Code → New Driver → Import**, paste this URL, then **Import** and **Save**:
   `https://raw.githubusercontent.com/brossow/hubitat-drivers/main/holmes-wemo-heater/holmes-wemo-heater.groovy`
2. Go to **Devices → Add Device → Virtual**. Give it a name and choose **Holmes Wemo Heater** as the type.
3. In the device's **Preferences**, enter the heater's IP address and click **Save Preferences**.

Within a few seconds the device should show the heater's mode, setpoint and temperature, and `healthStatus` should be `online`.

On its first refresh the driver changes the device's **Device Network Id** to the heater's MAC address. That's how the hub knows which device a live update from the heater belongs to. Don't create two devices for the same heater: the second one can't take the same network ID, and it won't get live updates.

## Attributes

| Attribute | Values | Notes |
|---|---|---|
| `heaterMode` | off, frostProtect, high, low, ecoSmart | The heater's own mode names |
| `switch` | on, off | On means any mode except Off |
| `thermostatMode` | off, heat | Every mode except Off counts as heat |
| `heatingSetpoint`, `thermostatSetpoint` | number | Whole degrees |
| `temperature` | number | Room temperature from the heater's own sensor |
| `thermostatOperatingState` | heating, idle | Heating when the heater is on and the room is below the setpoint. The heater doesn't report whether its element is running, so this follows its thermostat's logic. |
| `timeRemaining` | minutes | Auto-off timer; 0 when no timer is set |
| `healthStatus` | online, offline | Offline after two checks in a row get no answer |
| `signalStrength` | 0–100 | Wi-Fi signal as the heater reports it; checked every 30 minutes |
| `supportedThermostatModes`, `supportedThermostatFanModes`, `thermostatFanMode` | | Fixed values the Thermostat capability expects |
| `driverVersion` | | This driver's version |

The device's **Data** section also shows the heater's firmware, model, brand and the name it was given in the Wemo app.

## Commands

| Command | What it does |
|---|---|
| **On** / **Heat** | Turns the heater on in the mode chosen in Preferences (by default, the last heating mode used) |
| **Off** | Turns it off. This also clears any auto-off timer. |
| **Set Heater Mode** | Off, Frost Protect, High, Low or EcoSmart |
| **Set Heating Setpoint** | 40–85 °F (about 4–29 °C), whole degrees. Values outside the range are clamped, with a warning in the log. |
| **Set Thermostat Mode** | off or heat. Other thermostat modes log a warning and do nothing. |
| **Set Auto Off Timer** | Turns the heater off after 1–1440 minutes. If the heater is off, it's turned on first. |
| **Cancel Auto Off Timer** | See below |
| **Refresh** | Reads everything again |

Cooling, fan and schedule commands are part of Hubitat's Thermostat capability, but this heater can't do them. They log a warning and do nothing.

### Frost Protect

Frost Protect keeps the room at 40 °F (4 °C). The heater sets this itself, and it leaves the setpoint at 40 °F when you switch back to a heating mode. When the driver switches the heater out of Frost Protect, it puts back the setpoint you were using before.

A setpoint sent while the heater is in Frost Protect is saved for later and used when the heater goes back to a heating mode.

### EcoSmart

In EcoSmart the heater chooses between High and Low itself to hold the setpoint.

### Cancelling the timer

The heater has no "cancel timer" command. Switching it off clears the timer, so **Cancel Auto Off Timer** switches the heater off and straight back to the same mode and setpoint. You may hear it click off and on.

## Preferences

| Preference | Default | |
|---|---|---|
| Heater IP address | | Required |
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

- **`healthStatus` is offline.** Check that the heater is plugged in and on Wi-Fi, that its IP address hasn't changed, and that the hub can reach it (see [Before you start](#before-you-start)).
- **Changes made on the heater take a few minutes to show up.** Live updates aren't arriving. Check that the heater can reach the hub on TCP 39501, and that the device's Device Network Id is the heater's MAC address (12 hex digits). Polling keeps everything correct in the meantime.
- **The setpoint jumped to 40 °F.** The heater was put into Frost Protect, maybe from its buttons. See [Frost Protect](#frost-protect).

## Tests

`tests/run.sh` runs off-hub tests with Groovy 2.4 (the version the hub runs). It needs only Java 8 or later. GitHub Actions runs it on every push that touches this folder.

## License

Copyright 2026 brossow. Licensed under the [Apache License 2.0](LICENSE).
