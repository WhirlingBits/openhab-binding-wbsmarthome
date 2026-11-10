# WB Smarthome Binding

openHAB binding for Whirlingbits devices with the
[WB Smarthome local API](https://gitlab.whirlingbits.de/whirlingbits/wb-smarthome-protocol):
local push over WebSocket, no MQTT broker, no cloud.

Devices that only use the MQTT transport of the firmware don't need this binding: the MQTT binding
discovers them through Home Assistant MQTT discovery.

## Supported Things

| Thing type | Description |
|---|---|
| `device` | A device with the local API. Its channels are created from the device's own description. |

## Discovery

Devices are discovered with mDNS (`_wb-smarthome._tcp`). Devices that require a token show
"(token required)" in the inbox; add the token to the thing configuration after accepting it.

## Thing Configuration

| Name | Type | Description | Default | Required |
|---|---|---|---|---|
| `host` | text | Host name or IP address | | yes |
| `port` | integer | HTTP port of the local API | 80 | no |
| `token` | text | Access token, if the device requires one | | no |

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

## Towards openhab-addons

1. Copy this directory to `bundles/org.openhab.binding.wbsmarthome` of a fork of `openhab/openhab-addons`.
2. Remove `<relativePath/>`, the `basedirRoot` property, the `directory-maven-plugin` override and the
   repository from `pom.xml`; add the module to `bundles/pom.xml` and the feature to `features/...`.
3. Run `mvn spotless:apply` and a full `mvn clean install` (static analysis), then open the PR.
4. Reviewers may ask to use the shared Jetty `WebSocketFactory` of openHAB instead of the JDK HTTP client.
