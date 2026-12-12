# WB Smarthome Binding

openHAB binding for Whirlingbits devices with the
[WB Smarthome local API](https://gitlab.whirlingbits.de/whirlingbits/wb-smarthome-protocol):
local push over WebSocket, no MQTT broker, no cloud.

Devices that only use the MQTT transport of the firmware don't need this binding: the MQTT binding
discovers them through Home Assistant MQTT discovery.

## Installation

The binding is not part of the official openHAB distribution. Install it from its add-on store (a JSON file
published with every release on GitHub):

1. openHAB: *Settings → System Settings → JSON 3rd Party Add-on Service* (German UI: *JSON Drittanbieter Add-Ons*), field *URLs*:
   `https://github.com/WhirlingBits/openhab-binding-wbsmarthome/releases/latest/download/addons.json`
   (several stores: separated by `|`)
2. *Add-ons → Bindings*: install **WB Smarthome**.

**Update:** openHAB does not announce or install new versions of third-party add-ons. To update, uninstall the
binding and install it again; the Things and their configuration are kept. Details, rollback and notifications
about new releases: [docs/install-and-update.md](docs/install-and-update.md).

## Supported Things

| Thing type | Description |
|---|---|
| `device` | A device with the local API. Its channels are created from the device's own description. |

## Discovery

Devices are discovered with mDNS (`_wb-smarthome._tcp`). Devices that require a token show
"(token required)" in the inbox; add the token to the thing configuration after accepting it.

## Battery Powered Devices

Battery devices sleep and connect to openHAB on every wake-up (endpoint `ws://<openHAB>:8080/ws/wbsmarthome`):

1. Wake the device (e.g. press its button) and accept it from the inbox while it is awake. The binding tells the
   device the address of openHAB and creates a token for it (thing parameter `hubToken`).
2. While the device sleeps the thing stays ONLINE ("sleeping") with the last values until a wake-up is missed.
   Commands are queued and delivered at the next wake-up.
3. The description of the device is stored, so after a restart of openHAB it works without waking the device.

The endpoint uses the WebSocket authentication of openHAB: with the default setting "implicit user role" nothing
else is needed. If the implicit user role is disabled, create an API token and enter it as `openhabToken`.

## Thing Configuration

| Name | Type | Description | Default | Required |
|---|---|---|---|---|
| `host` | text | Host name or IP address | | yes |
| `port` | integer | HTTP port of the local API | 80 | no |
| `token` | text | Access token, if the device requires one | | no |
| `openhabToken` | text | openHAB API token, only for battery devices when the implicit user role is disabled | | no |
| `hubToken` | text | Created by the binding for battery devices | | no |
| `firmwareUrl` | text | Firmware manifest (`manifest.json`, protocol section 14.2) | | no |
| `firmwareHeader` | text | HTTP header for manifest and image, e.g. `PRIVATE-TOKEN: glpat-…` | | no |
| `displayLayout` | text | Displays only: layout to write to the device, JSON with an `item` (or `items` per field) per widget, see below. Easier: the [layout editor](#layout-editor) | | no |

## Displays (Tegulo)

Devices with a display ([Tegulo](https://gitlab.whirlingbits.de/whirlingbits/tegulo-firmware), methods
`Display.*`) **store their layout themselves**, with the data source of each widget per system. On every connect or
wake-up the binding reads it. **The device asks for values** (after the connect, when another page is shown and
every minute): the binding answers with the states of the openHAB items and sends the changes of the shown page
until the next request; taps and controls of the display become commands to the items.

### Layout editor

The binding brings a visual editor, the same as in the Home Assistant integration:
**`http://<openhab>:8080/wbsmarthome/display-editor/`**. It lists the displays that are connected, shows the
pages of one as a grid and lets you add widgets on free cells, move and resize them by dragging, set type, label,
icon (`mdi:...`), tap action and the openHAB item(s) of each widget (with a list of the items), and add, rename or
delete pages. **Save** stores the layout on the device:

- Only administrators can use it. Sign in with your openHAB user (the login page of openHAB opens), or enter an API
  token of an administrator (profile page of the Main UI → API tokens; kept for the tab, or in the browser if you
  tick "remember"). The session of the Main UI is not touched.
- The editor starts from the layout on the device and only changes the openHAB sources: the `homeassistant` sources
  of the same widgets stay. If the layout on the device was changed in the meantime (e.g. in Home Assistant), saving
  is refused instead of overwriting it: discard the changes to load it again.
- Titles and labels are cut to 39 bytes, fixed texts to 63 bytes (UTF-8), as the device stores them.
- A sleeping display must be awake to load its current layout and to save.
- The thing parameter `displayLayout` still works, but it wins whenever *it* is changed: leave it empty when you use
  the editor.

REST API of the editor (administrators): `GET /rest/wbsmarthome/displays`,
`GET /rest/wbsmarthome/displays/{thingUID}` (layout, its `version`, limits and widget catalog) and
`PUT /rest/wbsmarthome/displays/{thingUID}` with `{"layout": ..., "version": n}` (409 `layout_changed` if the
device has another version now).

### Layout as thing parameter

`displayLayout` is the way to edit the layout as text: pages with a grid and widgets (`clock`, `tile`,
`sensor`, `text`, `button` and the predefined `light`, `switch`, `thermostat`, `climate`, `cover`, `weather`,
`energy`, `media`, `car`), each widget with its item (`"item"`, short for `"source": {"openhab": ...}`) or one item
per field of the type (`"items"`; fields in the
[Display API](https://gitlab.whirlingbits.de/whirlingbits/tegulo-firmware/-/blob/main/docs/display-api.md#widgets)):

```json
{"home": "home", "pages": [
  {"id": "home", "title": "Office", "grid": {"cols": 4, "rows": 3}, "widgets": [
    {"id": "clock", "type": "clock", "col": 0, "row": 0, "col_span": 2, "row_span": 2},
    {"id": "desk", "type": "tile", "label": "Desk", "col": 2, "row": 0, "action": "toggle", "item": "Desk_Light"},
    {"id": "temp", "type": "sensor", "label": "Temperature", "col": 3, "row": 0, "item": "Office_Temperature"},
    {"id": "focus", "type": "button", "label": "Focus", "col": 2, "row": 1, "action": "press", "item": "Scene_Focus"},
    {"id": "heating", "type": "thermostat", "label": "Heating", "col": 0, "row": 2,
     "items": {"current": "Office_Temperature", "target": "Office_Setpoint", "mode": "Office_Mode"}},
    {"id": "blind", "type": "cover", "label": "Blind", "col": 1, "row": 2, "item": "Office_Shutter"},
    {"id": "more", "type": "button", "label": "More", "col": 3, "row": 2, "action": "page", "target_page": "detail"}
  ]},
  {"id": "detail", "title": "Detail", "nav": false, "widgets": []}
]}
```

- The binding writes the parameter to the device only when it changed since it was last written (it remembers
  that), keeping the `homeassistant` sources of the same widgets. A layout changed on the device afterwards (e.g.
  from Home Assistant) is followed, not overwritten. Empty: the binding never writes.
- The device checks the layout (ids `a-z 0-9 _`, at most 23 characters; grid up to 8 × 8; pages and widgets per
  page as reported by the device) and the binding logs the reason when it is rejected.
- Values: numbers keep their unit, `ON`/`OFF` tiles are highlighted. One item for a predefined widget gives its
  main value (a Dimmer also the brightness, a Color item also the colour, a Rollershutter also the position, 0 % =
  open); the others come from `items` per field. The thermostat takes `min`, `max` and `step` from the state
  description of its `target` item and the modes from the options of its `mode` item. Icons come from the
  `icon` of the widget in the layout, otherwise from the item category (`light`, `temperature`, `blinds`, ... or
  `mdi:...`). The device greys out values not renewed for 3 minutes.
- Taps and controls: `toggle` switches a Switch/Dimmer/Color item (`ON`/`OFF`) or moves a Rollershutter
  (`UP`/`DOWN`), `press` sends `ON` (e.g. to a Switch item that starts a scene or rule), the brightness slider a
  percent, thermostat −/+ the new target (with the unit of the item) and the chosen mode (String), the colour
  choice an HSB colour, cover buttons `UP`/`STOP`/`DOWN` and the position slider a percent (inverted for a
  Rollershutter), media buttons `PLAY`/`PAUSE`/`NEXT`/`PREVIOUS` to the Player item and the volume slider a
  percent. `page` stays on the device. Widgets without an
  openHAB source and actions a widget does not have are ignored.
- Invalid JSON sets the thing offline (configuration error).

## Firmware Updates

With `firmwareUrl` set, openHAB shows newer firmware versions on the thing page (Firmware). On install the
binding downloads the image (with `firmwareHeader`, if the registry needs credentials), checks size and SHA-256
and serves it under `http://<openhab>:8080/wbsmarthome/firmware/<token>`; the device downloads it from there
(`Sys.Update`) and restarts. Battery powered devices get the update at their next wake-up; openHAB cancels an
update that does not finish within its firmware update timeout (default 30 minutes).

## Channels

The channels follow the entities of the device. The channel id is the entity id, channels of an entity
(e.g. the target temperature of a thermostat) are `<entity>-<channel>`.

| Device entity / channel | Channel type | Item type |
|---|---|---|
| `switch`, `fan`, `siren`, ON/OFF channels (`power`, ...) | `switch` | Switch |
| `binary_sensor` | `switch-ro` | Switch |
| `number`, number channels (`temperature`, `percentage`, ...) | `number` | Number (range, step and unit from the device) |
| `sensor` with unit or state class | `number-ro` | Number |
| `select`, list channels (`mode`, `fan_mode`, ...) | `string` | String with options |
| `text`, `date`, `time`, `datetime`, `notify` | `string` | String |
| other state only values (`attributes`, `action`, JSON states) | `string-ro` | String |
| `button`, `scene` | `button` | Switch (send ON) |
| `cover` | `rollershutter` | Rollershutter (UP/DOWN/STOP, position) |
| `light` with brightness / color | `dimmer` / `color` | Dimmer / Color |
| `event`, `trigger`, `tag` | `trigger` | trigger channel (event type, `trigger`, or the tag id) |

When the device announces a changed entity list (e.g. after a firmware update), the channels are
updated automatically.

## Full Example

```java
Thing wbsmarthome:device:aquarium "Aquarium" [ host="192.168.1.50", token="secret" ]
```

```java
Switch Aquarium_Pump      "Pump"               { channel="wbsmarthome:device:aquarium:ch1" }
Number Aquarium_Water     "Water [%.1f °C]"    { channel="wbsmarthome:device:aquarium:water_temperature" }
String Thermostat_Mode    "Mode"               { channel="wbsmarthome:device:thermostat:hvac-mode" }
Number Thermostat_Target  "Target [%.1f °C]"   { channel="wbsmarthome:device:thermostat:hvac-temperature" }
```

```java
rule "Remote pressed"
when
    Channel "wbsmarthome:device:aquarium:remote" triggered press
then
    Aquarium_Pump.sendCommand(ON)
end
```

## Release

A tag `v1.1.0` builds the jar as version 1.1.0, pushes the tag to GitHub and creates the GitHub release with
the jar and `addons.json` (`.gitlab-ci.yml`, `tools/make_store.py`, `tools/github_release.py`). Needed once:
the public repository on GitHub, a CI/CD variable `GITHUB_TOKEN` (masked, protected; fine-grained token with
"Contents: read and write") and protected tags `v*`.
Step by step: [docs/install-and-update.md](docs/install-and-update.md#for-maintainers).

## Build

Java 21 and Maven 3.9.6 or newer:

```bash
mvn package -DskipChecks -Dspotless.check.skip=true
cp target/org.openhab.binding.wbsmarthome-*.jar <openhab>/addons/
```

The build uses the parent POM of openhab-addons (`org.openhab.addons.reactor.bundles`). The bundle needs
the openHAB feature `openhab-transport-mdns` for discovery (installed in a standard openHAB).

Test without hardware with the simulator of the Python library:

```bash
pip install "wb-smarthome[simulator] @ git+https://gitlab.whirlingbits.de/whirlingbits/wb-smarthome.git"
wb-smarthome-simulator --mdns --demo 5
```

openHAB for trying the binding (host network, HTTP on port 8180, console on 8102):

```bash
mvn package -DskipTests && cp target/org.openhab.binding.wbsmarthome-5.2.4.jar devenv/addons/
docker compose -f devenv/docker-compose.yml up -d
```

Several network interfaces (e.g. Docker bridges): openHAB may pick the wrong one as its address, and the devices
would get an unreachable hub and firmware address. Set it in *Settings → Network*, or in
`conf/services/runtime.cfg`: `org.openhab.network:primaryAddress=192.168.30.0/24` (your network).

## Towards openhab-addons

1. Copy this directory to `bundles/org.openhab.binding.wbsmarthome` of a fork of `openhab/openhab-addons`.
2. Remove `<relativePath/>`, the `basedirRoot` property, the `directory-maven-plugin` override and the
   repository from `pom.xml`; add the module to `bundles/pom.xml` and the feature to `features/...`.
3. Run `mvn spotless:apply` and a full `mvn clean install` (static analysis), then open the PR.
4. Reviewers may ask to use the shared Jetty `WebSocketFactory` of openHAB instead of the JDK HTTP client.
