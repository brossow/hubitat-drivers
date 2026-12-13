# Developing the Rheem EcoNet drivers

## Layout

| Path | What it is |
|---|---|
| `EcoNetThermostat.groovy`, `EcoNetWaterHeater.groovy` | The drivers users install. Each is one self-contained file. |
| `shared/EcoNetCommon.groovy` | Code both drivers use: login and retry backoff, polling, unit selection, command publishing, helpers. |
| `tools/build.py` | Copies the shared file into both drivers and checks the package is consistent. |
| `tests/` | Off-hub tests: a stand-in for the Hubitat sandbox, a fake EcoNet API, and test suites. |
| `tests/surface/` | Snapshots of each driver's capabilities, attributes, commands and preferences. |

## Shared code

The bottom of each driver, between the `BEGIN SHARED CODE` and `END SHARED CODE` markers, is a copy of `shared/EcoNetCommon.groovy`. Never edit it there. Edit the shared file, then:

```sh
python3 tools/build.py
```

Why not a Hubitat library (`#include`)? Hubitat Package Manager can only deliver a library inside a bundle zip exported from a hub, and anyone installing by Import URL would have to install the library first, then each driver, every time. Copying at build time gets the same single source without making users do anything differently.

Each driver supplies what the shared code needs from it: the `DRIVER_VERSION`, `LOG_TAG`, `UNIT_NOUN`, `UNIT_TITLE` and `ROSTER_KEY` fields, plus `initialize()`, `unitsIn(equip)` and `applyUnit(equip)`. The list is at the top of the shared file.

## Tests

```sh
tests/run.sh               # everything
tests/run.sh Selection     # only tests whose name contains "Selection"
```

All you need is Java 8 or later. The first run downloads Groovy 2.4.21, the version line the hub runs, into `~/.cache` and checks its checksum.

The suites:

- **SelectionTests** — which unit a device controls. Each test is a rule that exists because a real bug once made a device control the wrong unit. These run against both drivers.
- **LoginTests** — login, session expiry, retry backoff, polling.
- **ThermostatTests**, **WaterHeaterTests** — attributes and commands.
- **CommonTests** — what both drivers share beyond login: alert count, schedule status, the field log, and the check that a command took effect.
- **LiveUpdateTests** — the optional MQTT connection: connecting, reconnecting, merging partial updates. Hubitat's MQTT client is faked in `DriverBase.groovy`; the hub's real message format isn't, so live updates still need a hub test.
- **CommandInputTests** — every command, declared or implied by a capability, is called with the values other apps really send: none, an extra one, null, text for numbers, other capitalisation, junk. None may throw, and a value the driver can't read must be refused, never turned into a default action. A new command is covered automatically; a new capability needs its commands added to `CAPABILITY_COMMANDS`.
- **LogPrivacyTests** — no log line may contain a full serial, device id, account id, email address, token or password.
- **SurfaceTests** — the declared surface matches `tests/surface/`. 1.0 is a promise about these names, so changing one should be a decision. When it is one, run `UPDATE_SURFACE=1 tests/run.sh Surface` and commit the new snapshot along with the change.

Fixtures are built in `tests/Fixtures.groovy`, with record shapes taken from the EcoNet API. Every identifier in them is an obvious placeholder. **Never put a real serial number, device id, account id or email into a fixture or test**, including values copied from your own hub's logs.

GitHub Actions runs `build.py --check` and the tests on every push that touches `rheem-econet/`.

## Testing on a hub

HPM and the Import URL both read from `main`, so anything merged there reaches users. Work on a branch, and on your hub import the branch's raw URL into the existing driver (**Drivers Code → driver → Import**):

```
https://raw.githubusercontent.com/brossow/hubitat-drivers/<branch>/rheem-econet/EcoNetThermostat.groovy
https://raw.githubusercontent.com/brossow/hubitat-drivers/<branch>/rheem-econet/EcoNetWaterHeater.groovy
```

Then open the device and click **Save Preferences** so it starts again on the new code.

## Releasing

1. Set the version in both drivers: the header `Version:` line and `DRIVER_VERSION`. A pre-release such as `0.4.0-beta.1` is fine on a branch.
2. For the release itself, use the final version (`0.4.0`) in both drivers and in `packageManifest.json`, with `dateReleased` and `releaseNotes`. The release notes must not contain a double quote, backtick or dollar sign, because the release workflow passes them through a shell `echo`. `build.py --check` enforces both rules.
3. Merge to `main`. HPM users get the update from this point.

### Betas through HPM

HPM can offer a beta to people who opt in (HPM Settings, install pre-release versions, then pick the package). In `packageManifest.json` on `main`, add `betaVersion` and `betaReleaseNotes` to the package, and a `betaLocation` raw URL to each driver, pointing at the beta branch.

Number HPM betas with digits only, below the release they lead to: `0.9.1`, `0.9.2` and so on for 1.0. HPM drops everything but digits and dots before comparing versions, so `1.0.0-beta.2` would become 1.0.0.2, rank above 1.0.0, and testers would never be offered the release. HPM's comparison also treats a version as newer if any later part is bigger (it rates 0.5.2 above 0.9.1), so don't publish a stable release while a beta is out, or testers may be moved back to it. `build.py --check` accepts drivers that match either `version` or `betaVersion`. When the release ships, remove the beta keys.
4. Tag `rheem-econet/vX.Y.Z` and push the tag. That creates the GitHub release.
