# Bambu Lab → Hubitat Integration

> **Not released.** This driver isn't in Hubitat Package Manager and isn't supported. It's kept here as reference. It builds on jonnyborbs's [Bambu Lab 3D Printer driver](https://github.com/jonnyborbs/hubitat-bambu-printers) — if you want a maintained, released Bambu integration, start there.

Monitor your Bambu Lab 3D printer from a Hubitat Elevation dashboard. Live status tiles show print progress, temperatures, filament state, and AMS contents — all updated in real time directly from the printer's local MQTT broker. No extra hardware, no Docker, no bridge device required.

![Dark theme status + AMS tile](screenshot-dark.png)

---

## How it works

```
Printer (LAN MQTT) → Hubitat driver (MQTT client) → Dashboard tiles
```

The driver opens a direct TLS connection to the printer's on-board MQTT broker (port 8883), authenticating with your LAN access code. The companion app serves the visual dashboard tile pages and handles notifications and automations.

Everything runs over your local network. "LAN Only Mode" does not need to be enabled — the MQTT broker is always accessible on the LAN. Remote access and the Bambu Handy app are unaffected.

---

## Components

| File | Purpose |
|---|---|
| `bambu-printer.groovy` | Hubitat device driver — MQTT client, parses printer telemetry, exposes all attributes |
| `bambu-lab-app.groovy` | Hubitat app — dashboard tile serving (via OAuth), notifications, automations |

---

## Setup

### 1. Find your printer credentials

Before installing anything, collect these from your printer's touchscreen:

| Value | Where to find it |
|---|---|
| **IP Address** | Touchscreen: Settings → Network. Recommended: reserve a static DHCP lease in your router so the address doesn't change. |
| **Serial Number** | Touchscreen: Settings → Device Info. Also shown in Bambu Studio on the Device tab. |
| **LAN Access Code** | Touchscreen: Settings → Network (eight-character code below the IP address). |

### 2. Install the driver and app

**Via Hubitat Package Manager (recommended):** search for **Bambu Lab Printer** and install. Both components are installed in one step.

**Manual install:**

1. In Hubitat, go to **Drivers Code** → **+ New Driver** → **Import**
   Paste: `https://raw.githubusercontent.com/brossow/hubitat-drivers/main/bambu-lab/bambu-printer.groovy`
2. Go to **Apps Code** → **+ New App** → **Import**
   Paste: `https://raw.githubusercontent.com/brossow/hubitat-drivers/main/bambu-lab/bambu-lab-app.groovy`
3. **Important:** on the Apps Code page for Bambu Lab Printer, click **OAuth** → **Enable OAuth** — required for dashboard tiles

### 3. Create the device

1. Go to **Devices** → **Add Device** → **Virtual**
2. Give it a name (e.g. "Bambu X1C")
3. Set **Type** to **Bambu Lab Printer** (namespace: brossow)
4. Click **Create Device**
5. In **Preferences**, fill in your printer's IP address, serial number, and LAN access code
6. Click **Save Preferences** — the driver connects immediately

If the connection succeeds, `connectionStatus` will show **connected** in Current States within a few seconds.

### 4. Install the app

1. Go to **Apps** → **+ Add User App** → **Bambu Lab Printer**
2. Select the printer device you created
3. Configure tile appearance, notifications, and automations as desired
4. Click **Done**

### 5. Add the dashboard tile

1. Open or create a Hubitat dashboard
2. Add an **Attribute** tile:
   - Device: your Bambu Lab Printer device
   - Attribute: **`html`** — combined status + AMS tile
3. Give the tile plenty of vertical space — portrait orientation (taller than wide) works well
4. **Recommended:** in dashboard settings → **Templates** → **Attribute** → **default** state → set **Background Color** transparency to 0. This lets the tile's own background show through. (Affects all Attribute tiles on that dashboard.)

Optionally, add a second **Attribute** tile using attribute **`htmlAms`** for a standalone AMS filament tile — useful for wide layouts.

---

## App settings

The app's version shows in small text at the bottom of its main page (**Apps → Bambu Lab Printer**), e.g. *Bambu Lab Printer v1.0.0*. It's read from the code, so it's right as soon as you save new app code, without clicking **Done**. The driver's version is the device's `driverVersion` attribute.

### Tile Appearance

**Color theme:**
- **Dark** (default) — calibrated for dark dashboard backgrounds (~#1C1C1C)
- **Light** — calibrated for light dashboard backgrounds (~#F8F8F8)

Both themes meet WCAG AA contrast standards.

**Show AMS filament section in combined tile** — when enabled (default), the `html` tile shows printer status on top and AMS filament below. Auto-hides if no AMS data is reported by the printer.

**AMS tile columns:**
- **Auto** (default) — browser fits as many columns as tile width allows (min 160px per unit)
- **1–4, 6, 8, 12** — fixed column count; capped at the number of AMS units present

### Notifications

Configure which events trigger push notifications. Notifications are sent to any Hubitat-compatible notification device (e.g. the Hubitat mobile app).

| Trigger | Default |
|---|---|
| Print finished (includes filename and elapsed time) | On |
| Print started | Off |
| Print paused | Off |
| Printer error | On |
| Filament type changed | Off |

### Automations

Control switches and dimmers based on printer events. An optional **hub mode restriction** limits automations to specific modes.

| Event | Actions available |
|---|---|
| Print starts | Turn switches ON / OFF |
| Print pauses | Turn switches ON / OFF |
| Print finishes | Turn switches ON / OFF; set dimmers to a level |
| Printer error | Turn switches ON |

---

## Dashboard tile details

### Combined tile (`html` attribute)

Shows:
- **Printer state** — Idle / Preparing / Printing / Paused / Finished / Failed, color-coded
- **File name** — the print job name
- **Progress bar** — percentage, layer count, elapsed time, and estimated time remaining
- **Temperatures** — nozzle, bed, and chamber. Color-coded: neutral when idle, amber when heating, green when at target
- **Speed + filament** — current speed profile and magnitude, plus active filament type with color swatch (shown during active prints)
- **AMS section** — all filament units with color swatches, material types, and remaining percentages; active tray highlighted (when enabled and AMS data available)
- **Connection indicator** — small dot in the footer showing MQTT connection state
- **Timestamp** — last data received, displayed in your local timezone
- **Auto-refresh** — tile reloads every 30 seconds automatically

### AMS-only tile (`htmlAms` attribute)

Same AMS content, served independently. Useful for wide layouts with status and filament on separate tiles side by side.

### How the tiles load

The `html` and `htmlAms` attributes don't hold the tile itself. Each holds a small iframe pointing at the app's endpoint on your hub, e.g. `http://<hub IP>/apps/api/<app id>/tile?access_token=…`, and the dashboard loads the live page from there. The app writes these when it's installed, when you click **Done**, and when you open its page. It also re-checks them every hour and a minute after each hub restart, so they follow the hub to a new address. A check that finds nothing changed sends no event and writes nothing.

---

## Device attributes

All attributes are exposed as standard Hubitat device state and available in Rule Machine, automations, and additional dashboard tiles.

| Attribute | Type | Description |
|---|---|---|
| `connectionStatus` | string | `connected` · `disconnected` |
| `printerState` | string | `IDLE` · `PREPARE` · `RUNNING` · `PAUSE` · `FINISH` · `FAILED` |
| `printFile` | string | Current print job filename, or `—` when there is none |
| `printProgress` | number | Progress 0–100% |
| `printElapsed` | string | Elapsed print time (H:MM, tracked locally, updated every minute). A finished or failed print keeps its time until the next print starts |
| `remainingTime` | number | Estimated minutes remaining |
| `currentLayer` | number | Current layer number |
| `totalLayers` | number | Total layer count |
| `nozzleTemp` | number | Nozzle temperature (°C) |
| `nozzleTargetTemp` | number | Nozzle target temperature (°C) |
| `bedTemp` | number | Bed temperature (°C) |
| `bedTargetTemp` | number | Bed target temperature (°C) |
| `chamberTemp` | number | Chamber temperature (°C) |
| `speedLevel` | string | Speed profile: Quiet · Standard · Sport · Ludicrous |
| `speedMagnitude` | number | Speed percentage |
| `filamentType` | string | Active tray material (e.g. PLA, PETG) |
| `filamentColor` | string | Active tray color (#RRGGBB) |
| `amsSummary` | string | Compact AMS summary (e.g. `A0T0:PLA/FF0000/75%`), or `none` when no AMS is connected |
| `amsTrayNow` | number | Active tray global index (255 = none / external spool) |
| `chamberLight` | string | Chamber light state: `on` · `off` (read-only) |
| `printError` | string | Error code (`"0"` = no error) |
| `wifiSignal` | string | WiFi signal strength; updated at most every 5 minutes (`—` until first reported) |
| `cameraUrl` | string | RTSP stream URL (`—` until first reported) |
| `lastUpdate` | string | ISO-8601 UTC timestamp of last MQTT data; updated once a minute and on state changes (`—` until the first message) |
| `html` | string | iframe stub for the combined dashboard tile |
| `htmlAms` | string | iframe stub for the standalone AMS tile |
| `driverVersion` | string | Installed driver version, under **Current States** on the device page |

---

## Troubleshooting

**Device shows `connectionStatus: disconnected` immediately after saving**
- Verify the printer IP address is correct and that the hub can reach it (try pinging from a device on the same network)
- Double-check the LAN access code — transcription errors are common; re-copy it from the touchscreen
- Ensure nothing on your network is blocking TCP port 8883 between the hub and the printer
- Turn on **Debug Logging** in device preferences and review the Hubitat live log for the specific error message

**Driver connects but status never updates / attributes stay stale**
- P1 and A1 printers send only what changed in each message; the driver merges these updates and also asks for a full status report every **Status Refresh Interval**. The minimum is 300 seconds, because frequent full reports can make P1-series printers lag
- If a field is still blank a few minutes after connecting, click **Refresh** on the device to request a full report now
- The driver watches for prolonged silence from the printer and triggers an automatic full reconnect when it detects a stale connection

**Tiles went blank after the hub's IP address changed**
- The tile URLs contain the hub's address (see [How the tiles load](#how-the-tiles-load)). The app re-points them a minute after the hub restarts and checks hourly in between, so they should come back on their own within an hour
- To fix it straight away, open **Apps → Bambu Lab Printer** and click **Done**
- If you updated the app code from a version before this check existed, click **Done** once after updating so the restart and hourly checks get set up

**Dashboard tiles are blank when viewing remotely**
- The tile `src` URLs point to your hub's local IP. They only load when your browser can reach that address directly — on your local network, or over a VPN. Hubitat cloud dashboard relay will show blank iframes. This is a known limitation of the iframe tile architecture.

**Dashboard tile shows "Please select an attribute"**
- Set the tile attribute to `html` (not a state or other attribute)

**Hubitat app page shows no OAuth tiles / tiles don't load**
- OAuth must be enabled: Apps Code → Bambu Lab Printer → OAuth → Enable OAuth → Save
- Reinstall the app (remove and re-add) to regenerate the access token if needed

**AMS section not appearing**
- Confirm "Show AMS filament section" is enabled in app settings
- AMS data is included in the MQTT payload automatically when an AMS is connected
- Click **Refresh** on the device page to request a full status push

**Direct SSL connection doesn't work on my hub**
- Use the optional MQTT relay: set up a local Mosquitto broker that relays the printer topic, then configure **MQTT Relay Host** and **MQTT Relay Port** in device preferences

---

## Compatibility

- **Tested on:** Bambu Lab X1C
- **Expected to work:** X1, P1S, P1P, A1, A1 Mini — same MQTT protocol
- **AMS Lite:** untested but expected to work (reports through the same MQTT fields)
- **Multiple AMS units:** supported, up to 12 (the hardware maximum)
- **Multi-nozzle printers** (X2D, H2D): single-nozzle display only in v1; contributions welcome once those payload formats are documented

---

## Tests

```sh
tests/run.sh               # everything
tests/run.sh ams           # only tests whose name contains "ams"
```

The off-hub tests load the driver into a small stand-in for the Hubitat sandbox, feed it printer messages (full X1C-style reports and P1-style partial ones) with a clock the tests control, and check the events it sends. The app tests do the same for the companion app, moving the hub to a new address and checking that the tiles follow it. All you need is Java 8 or later; Groovy 2.4.21, the version the hub runs, is downloaded on first use. GitHub Actions runs them on every push that touches this folder.

---

## Credits

This integration is based in part on the [Bambu Lab 3D Printer driver and app](https://github.com/jonnyborbs/hubitat-bambu-printers) by jonnyborbs, used under the Apache License 2.0. The MQTT connection handling, device preferences (including the optional MQTT relay), parts of the status parsing, and the notification and automation pages follow that project; they have been modified and extended here. The dashboard tiles and AMS display are original to this project.

---

## License

Licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE).

<sub>If this driver is useful to you, [donations](https://www.paypal.me/brossow) are welcome but never expected.</sub>
