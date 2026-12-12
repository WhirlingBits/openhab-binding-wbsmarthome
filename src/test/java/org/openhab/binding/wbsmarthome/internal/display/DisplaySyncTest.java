/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.wbsmarthome.internal.display;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openhab.binding.wbsmarthome.internal.api.WbSmarthomeClient;
import org.openhab.core.items.Item;
import org.openhab.core.library.items.NumberItem;
import org.openhab.core.library.items.RollershutterItem;
import org.openhab.core.library.items.StringItem;
import org.openhab.core.library.items.SwitchItem;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.HSBType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.OpenClosedType;
import org.openhab.core.library.types.PercentType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.types.UpDownType;
import org.openhab.core.types.Command;
import org.openhab.core.types.UnDefType;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Displays: layout for the device, values, taps (without OSGi, with a fake device).
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public class DisplaySyncTest {

    /** Stored on the device: sources of openHAB and Home Assistant side by side */
    private static final String STORED = """
            {"home": "home", "pages": [
              {"id": "home", "title": "Office", "grid": {"cols": 4, "rows": 3}, "widgets": [
                {"id": "clock", "type": "clock", "col": 0, "row": 0, "col_span": 2, "row_span": 2},
                {"id": "desk", "type": "tile", "label": "Desk", "col": 2, "row": 0, "action": "toggle",
                 "source": {"homeassistant": "light.desk", "openhab": "Desk_Light"}},
                {"id": "temp", "type": "sensor", "label": "Temperature", "col": 3, "row": 0, "source": {"openhab": "Office_Temp"}},
                {"id": "focus", "type": "button", "label": "Focus", "col": 2, "row": 1, "action": "press", "source": {"openhab": "Scene_Focus"}},
                {"id": "blind", "type": "tile", "label": "Blind", "col": 3, "row": 1, "action": "toggle", "source": {"openhab": "Blind"}},
                {"id": "note", "type": "text", "col": 0, "row": 2, "col_span": 2, "source": {"openhab": "Note"}},
                {"id": "ha_only", "type": "tile", "col": 2, "row": 2, "action": "toggle", "source": {"homeassistant": "switch.x"}}
              ]}
            ], "version": 1}
            """;

    /** The thing parameter: "item" as short form of the openHAB source */
    private static final String PARAMETER = """
            {"pages": [{"id": "home", "title": "Edited in openHAB", "widgets": [
              {"id": "desk", "type": "tile", "col": 0, "action": "toggle", "item": "Desk_Light"},
              {"id": "temp", "type": "sensor", "col": 1, "item": "Office_Temp"}
            ]}]}
            """;

    /** Fake device: stores the layout like the firmware and records the calls */
    private static class FakeDevice implements DisplaySync.Rpc {
        final List<String> methods = new ArrayList<>();
        final List<JsonObject> params = new ArrayList<>();
        @Nullable
        JsonObject layout;
        boolean display = true;
        /** firmware with Display.Request (GetInfo reports request_interval_s) */
        boolean requests = false;

        @Override
        public JsonElement call(String method, @Nullable JsonObject p) throws Exception {
            if (!display) {
                throw new WbSmarthomeClient.RpcException(-32601, "method not found");
            }
            methods.add(method);
            JsonObject params = p != null ? p : new JsonObject();
            this.params.add(params);
            JsonObject result = new JsonObject();
            switch (method) {
                case "Display.GetInfo" -> {
                    result.addProperty("kind", "lcd");
                    if (requests) {
                        result.addProperty("request_interval_s", 60);
                    }
                }
                case "Display.GetLayout" -> {
                    JsonObject l = layout;
                    result.add("layout", l != null ? l.deepCopy() : new JsonObject());
                }
                case "Display.SetLayout" -> layout = params.getAsJsonObject("layout").deepCopy();
                case "Display.SetValues" -> result.addProperty("applied", params.getAsJsonArray("values").size());
                default -> throw new WbSmarthomeClient.RpcException(-32601, "method not found");
            }
            return result;
        }

        long count(String method) {
            return methods.stream().filter(method::equals).count();
        }

        JsonObject lastValues() {
            for (int i = methods.size() - 1; i >= 0; i--) {
                if ("Display.SetValues".equals(methods.get(i))) {
                    JsonObject byWidget = new JsonObject();
                    for (JsonElement v : params.get(i).getAsJsonArray("values")) {
                        byWidget.add(v.getAsJsonObject().get("widget").getAsString(), v);
                    }
                    return byWidget;
                }
            }
            return new JsonObject();
        }

        JsonObject widget(String id) {
            JsonObject l = layout;
            assertNotNull(l);
            return DisplaySync.widgets(l).stream().filter(w -> id.equals(w.get("id").getAsString())).findFirst()
                    .orElseThrow();
        }
    }

    private final Map<String, Item> items = new HashMap<>();
    private final List<String> commands = new ArrayList<>();
    private final FakeDevice device = new FakeDevice();
    private @Nullable String written;
    private ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final SwitchItem desk = new SwitchItem("Desk_Light");
    private final NumberItem temp = new NumberItem("Office_Temp");
    private final SwitchItem scene = new SwitchItem("Scene_Focus");
    private final RollershutterItem blind = new RollershutterItem("Blind");
    private final StringItem note = new StringItem("Note");

    @BeforeEach
    public void setUp() {
        scheduler = Executors.newSingleThreadScheduledExecutor();
        desk.setState(OnOffType.ON);
        temp.setState(new DecimalType("21.50"));
        scene.setState(OnOffType.OFF);
        blind.setState(new PercentType(0));
        note.setState(new StringType("Fenster zu"));
        for (Item item : List.of(desk, temp, scene, blind, note)) {
            items.put(item.getName(), item);
        }
        device.layout = JsonParser.parseString(STORED).getAsJsonObject();
    }

    @AfterEach
    public void tearDown() {
        scheduler.shutdownNow();
    }

    private DisplaySync sync(String parameter) {
        return new DisplaySync("test", parameter, items::get, (name, command) -> commands.add(name + "=" + command),
                scheduler, () -> written, version -> written = version);
    }

    @Test
    public void layoutKeepsSourcesAndItemIsShortForm() {
        JsonObject layout = DisplaySync
                .deviceLayout(DisplaySync.normalize(JsonParser.parseString(PARAMETER).getAsJsonObject()));
        JsonObject first = DisplaySync.widgets(layout).get(0);
        assertFalse(first.has("item"));
        assertEquals("Desk_Light", DisplaySync.source(first, "openhab"));
        assertTrue(layout.get("version").getAsLong() > 0);

        JsonObject stored = DisplaySync.deviceLayout(JsonParser.parseString(STORED).getAsJsonObject());
        assertEquals("light.desk", DisplaySync.source(DisplaySync.widgets(stored).get(1), "homeassistant"));
    }

    @Test
    public void invalidConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> sync("{pages: ["));
        assertThrows(IllegalArgumentException.class, () -> sync("[1, 2]"));
    }

    @Test
    public void readsTheLayoutAndSendsOnlyValues() {
        DisplaySync sync = sync("");
        sync.connected(device);
        assertTrue(sync.isDisplay());
        assertEquals(List.of("Display.GetInfo", "Display.GetLayout", "Display.SetValues"), device.methods,
                "the configuration on the device is not touched");

        JsonObject values = device.lastValues();
        assertEquals("ON", values.getAsJsonObject("desk").get("state").getAsString());
        assertEquals("21.5", values.getAsJsonObject("temp").get("state").getAsString());
        assertEquals("0", values.getAsJsonObject("blind").get("state").getAsString());
        assertEquals("%", values.getAsJsonObject("blind").get("unit").getAsString());
        assertEquals("Fenster zu", values.getAsJsonObject("note").get("state").getAsString());
        assertFalse(values.has("ha_only"), "Home Assistant sources are not openHAB's business");
        assertFalse(values.has("focus"), "buttons show no value");
        assertFalse(values.has("clock"));
        assertEquals(java.util.Set.of("Desk_Light", "Office_Temp", "Blind", "Note"), sync.items());
    }

    @Test
    public void parameterIsWrittenOnceWithTheOtherSourcesKept() {
        sync(PARAMETER).connected(device);
        assertEquals(1, device.count("Display.SetLayout"));
        assertEquals("Edited in openHAB",
                device.layout.getAsJsonArray("pages").get(0).getAsJsonObject().get("title").getAsString());
        JsonObject deskWidget = device.widget("desk");
        assertEquals("Desk_Light", DisplaySync.source(deskWidget, "openhab"));
        assertEquals("light.desk", DisplaySync.source(deskWidget, "homeassistant"), "Home Assistant's source kept");
        assertNotNull(written);

        // restart of openHAB: same parameter, nothing is written
        sync(PARAMETER).connected(device);
        assertEquals(1, device.count("Display.SetLayout"));

        // Home Assistant changed the layout on the device: openHAB follows it instead of overwriting it
        device.layout = JsonParser.parseString(STORED).getAsJsonObject();
        DisplaySync sync = sync(PARAMETER);
        sync.connected(device);
        assertEquals(1, device.count("Display.SetLayout"));
        assertTrue(device.lastValues().has("blind"));

        // the parameter was edited: written again
        sync(PARAMETER.replace("Edited in openHAB", "Edited again")).connected(device);
        assertEquals(2, device.count("Display.SetLayout"));
    }

    private static JsonObject request(String reason, long version, String widgets, String watch) {
        return JsonParser
                .parseString("{\"reason\": \"" + reason + "\", \"layout_version\": " + version
                        + ", \"page\": \"home\", \"widgets\": " + widgets + ", \"watch\": " + watch + "}")
                .getAsJsonObject();
    }

    @Test
    public void valuesOnlyOnRequest() {
        device.requests = true;
        DisplaySync sync = sync("");
        sync.connected(device);
        assertEquals(List.of("Display.GetInfo", "Display.GetLayout"), device.methods, "the device asks for values");
        assertTrue(sync.items().isEmpty());

        sync.handleRequest(
                request("connect", 1, "[\"desk\", \"temp\", \"focus\", \"ha_only\", \"clock\"]", "[\"desk\"]"));
        assertEquals(java.util.Set.of("desk", "temp"), device.lastValues().keySet(), "only openHAB's, with a value");
        assertEquals(java.util.Set.of("Desk_Light"), sync.items(), "changes only of the watched widgets");
        sync.itemChanged("Office_Temp"); // not watched: nothing planned
        sync.flush();
        assertEquals(1, device.count("Display.SetValues"));

        // a page with other widgets is shown
        sync.handleRequest(request("page", 1, "[\"blind\", \"note\"]", "[\"blind\", \"note\"]"));
        assertEquals(java.util.Set.of("blind", "note"), device.lastValues().keySet());
        assertEquals(java.util.Set.of("Blind", "Note"), sync.items());

        // the layout changed on the device (Home Assistant): read again before answering
        JsonObject changed = JsonParser.parseString(
                STORED.replace("\"version\": 1", "\"version\": 2").replace("\"Office_Temp\"}", "\"Desk_Light\"}"))
                .getAsJsonObject();
        device.layout = changed;
        sync.handleRequest(request("refresh", 2, "[\"temp\"]", "[]"));
        assertEquals(2, device.count("Display.GetLayout"));
        assertEquals("ON", device.lastValues().getAsJsonObject("temp").get("state").getAsString());
        assertTrue(sync.items().isEmpty());

        sync.dispose();
        sync.handleRequest(request("refresh", 2, "[\"temp\"]", "[]"));
        assertEquals(3, device.count("Display.SetValues"), "nothing after dispose");
    }

    @Test
    public void deviceWithoutDisplay() {
        device.display = false;
        DisplaySync sync = sync(PARAMETER);
        sync.connected(device);
        assertFalse(sync.isDisplay());
        sync.itemChanged("Desk_Light");
        assertTrue(device.methods.isEmpty());
        assertNull(written);
    }

    @Test
    public void changesAreSentTogether() throws InterruptedException {
        DisplaySync sync = sync("");
        sync.connected(device);
        desk.setState(OnOffType.OFF);
        temp.setState(new DecimalType(22));
        sync.itemChanged("Desk_Light");
        sync.itemChanged("Office_Temp");
        sync.itemChanged("Unknown_Item");
        long deadline = System.currentTimeMillis() + 3000;
        while (device.count("Display.SetValues") < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(2, device.count("Display.SetValues"), "one batch for both changes");
        JsonObject values = device.lastValues();
        assertEquals(2, values.size());
        assertEquals("OFF", values.getAsJsonObject("desk").get("state").getAsString());
        assertEquals("22", values.getAsJsonObject("temp").get("state").getAsString());
    }

    private static JsonObject action(String widget, String action, @Nullable Double value) {
        return action(widget, action, value, null);
    }

    private static JsonObject action(String widget, String action, @Nullable Double value, @Nullable String option) {
        JsonObject params = new JsonObject();
        params.addProperty("widget", widget);
        params.addProperty("action", action);
        if (value != null) {
            params.addProperty("value", value);
        }
        if (option != null) {
            params.addProperty("option", option);
        }
        return params;
    }

    @Test
    public void tapsSendOnlyConfiguredCommands() {
        DisplaySync sync = sync("");
        sync.connected(device);
        assertTrue(sync.onAction(action("desk", "toggle", null)));
        assertTrue(sync.onAction(action("focus", "press", null)));
        assertTrue(sync.onAction(action("blind", "toggle", null)));
        assertEquals(List.of("Desk_Light=OFF", "Scene_Focus=ON", "Blind=DOWN"), commands);

        assertFalse(sync.onAction(action("ha_only", "toggle", null)), "Home Assistant's widget");
        assertFalse(sync.onAction(action("desk", "press", null)), "desk is a toggle");
        assertFalse(sync.onAction(action("temp", "toggle", null)), "sensor without action");
        assertFalse(sync.onAction(action("desk", "page", null)));
        assertFalse(sync.onAction(action("unknown", "toggle", null)));
        assertFalse(sync.onAction(new JsonObject()));
        assertEquals(3, commands.size());
    }

    /** Predefined widgets: one item for the widget, or one per field */
    private static final String WIDGETS = """
            {"pages": [{"id": "home", "widgets": [
              {"id": "ceiling", "type": "light", "source": {"openhab": "Ceiling"}},
              {"id": "heating", "type": "thermostat", "col": 1, "source": {"openhab": {"current": "Living_Temp", "target": "Living_Setpoint", "mode": "Living_Mode"}}},
              {"id": "shutter", "type": "cover", "col": 2, "source": {"openhab": "Shutter"}},
              {"id": "music", "type": "media", "col": 3, "source": {"openhab": {"state": "Player", "title": "Title"}}},
              {"id": "car", "type": "car", "row": 1, "source": {"openhab": {"battery": "Car_Battery", "range": "Car_Range", "charging": "Car_Charging"}}},
              {"id": "pv", "type": "energy", "col": 1, "row": 1, "source": {"openhab": {"power": "PV_Power"}}}
            ]}], "version": 5}
            """;

    /** Items with a dimension need a unit provider (metric) */
    private static final org.openhab.core.i18n.UnitProvider UNITS = org.mockito.Mockito
            .mock(org.openhab.core.i18n.UnitProvider.class, inv -> {
                Object dimension = inv.getArguments().length > 0 ? inv.getArgument(0) : null;
                if (dimension == javax.measure.quantity.Temperature.class) {
                    return org.openhab.core.library.unit.SIUnits.CELSIUS;
                }
                if (dimension == javax.measure.quantity.Power.class) {
                    return org.openhab.core.library.unit.Units.WATT;
                }
                if (dimension == javax.measure.quantity.Length.class) {
                    return org.openhab.core.library.unit.MetricPrefix.KILO(org.openhab.core.library.unit.SIUnits.METRE);
                }
                if (dimension == javax.measure.quantity.Dimensionless.class) {
                    return org.openhab.core.library.unit.Units.PERCENT;
                }
                return org.mockito.Mockito.RETURNS_DEFAULTS.answer(inv);
            });

    @Test
    public void predefinedWidgets() {
        var ceiling = new org.openhab.core.library.items.DimmerItem("Ceiling");
        ceiling.setState(new PercentType(70));
        NumberItem livingTemp = new NumberItem("Number:Temperature", "Living_Temp", UNITS);
        livingTemp.setState(new QuantityType<>("20.5 °C"));
        NumberItem setpoint = new NumberItem("Number:Temperature", "Living_Setpoint", UNITS);
        setpoint.setState(new QuantityType<>("21 °C"));
        StringItem mode = new StringItem("Living_Mode");
        mode.setState(new StringType("heat"));
        RollershutterItem shutter = new RollershutterItem("Shutter");
        shutter.setState(new PercentType(40));
        var player = new org.openhab.core.library.items.PlayerItem("Player");
        player.setState(org.openhab.core.library.types.PlayPauseType.PLAY);
        StringItem title = new StringItem("Title");
        title.setState(new StringType("Clair de Lune"));
        NumberItem battery = new NumberItem("Number:Dimensionless", "Car_Battery", UNITS);
        battery.setState(new QuantityType<>("78 %"));
        NumberItem range = new NumberItem("Number:Length", "Car_Range", UNITS);
        range.setState(new QuantityType<>("412 km"));
        SwitchItem charging = new SwitchItem("Car_Charging");
        charging.setState(OnOffType.ON);
        NumberItem pv = new NumberItem("Number:Power", "PV_Power", UNITS);
        pv.setState(new QuantityType<>("3400 W"));
        for (Item item : List.of(ceiling, livingTemp, setpoint, mode, shutter, player, title, battery, range, charging,
                pv)) {
            items.put(item.getName(), item);
        }
        device.layout = JsonParser.parseString(WIDGETS).getAsJsonObject();
        device.requests = true;
        DisplaySync sync = sync("");
        sync.connected(device);
        sync.handleRequest(request("connect", 5, "[\"ceiling\", \"heating\", \"shutter\", \"music\", \"car\", \"pv\"]",
                "[\"heating\"]"));
        JsonObject v = device.lastValues();
        assertEquals(
                JsonParser.parseString("{\"widget\": \"ceiling\", \"state\": \"on\", \"attrs\": {\"brightness\": 70}}"),
                v.get("ceiling"));
        assertEquals(JsonParser.parseString("{\"widget\": \"heating\", \"state\": \"20.5\", \"unit\": \"°C\", "
                + "\"attrs\": {\"target\": 21, \"mode\": \"heat\"}}"), v.get("heating"));
        assertEquals(
                JsonParser.parseString("{\"widget\": \"shutter\", \"state\": \"open\", \"attrs\": {\"position\": 60}}"),
                v.get("shutter"), "openHAB 0 % is open, the widget shows 100 as open");
        assertEquals(JsonParser.parseString(
                "{\"widget\": \"music\", \"state\": \"playing\", " + "\"attrs\": {\"title\": \"Clair de Lune\"}}"),
                v.get("music"));
        assertEquals(JsonParser.parseString("{\"widget\": \"car\", \"state\": \"78\", "
                + "\"attrs\": {\"range\": \"412 km\", \"charging\": true}}"), v.get("car"));
        assertEquals(JsonParser.parseString("{\"widget\": \"pv\", \"state\": \"3400\", \"unit\": \"W\"}"), v.get("pv"));
        assertEquals(java.util.Set.of("Living_Temp", "Living_Setpoint", "Living_Mode"), sync.items());

        ceiling.setState(PercentType.ZERO);
        sync.handleRequest(request("page", 5, "[\"ceiling\"]", "[]"));
        assertEquals(
                JsonParser.parseString(
                        "{\"widget\": \"ceiling\", \"state\": \"off\", \"attrs\": {\"brightness\": null}}"),
                device.lastValues().get("ceiling"));

        // controls: commands to the item of the field
        assertTrue(sync.onAction(action("ceiling", "set", 30.4)));
        assertTrue(sync.onAction(action("ceiling", "toggle", null)));
        assertTrue(sync.onAction(action("heating", "set", 21.5)));
        assertTrue(sync.onAction(action("shutter", "down", null)));
        assertTrue(sync.onAction(action("shutter", "stop", null)));
        assertTrue(sync.onAction(action("music", "play_pause", null)));
        assertTrue(sync.onAction(action("music", "next", null)));
        assertEquals(List.of("Ceiling=30", "Ceiling=ON", "Living_Setpoint=21.5 °C", "Shutter=DOWN", "Shutter=STOP",
                "Player=PAUSE", "Player=NEXT"), commands);
        assertFalse(sync.onAction(action("music", "up", null)), "a player has no up");
        assertFalse(sync.onAction(action("car", "toggle", null)), "no controls");
        assertFalse(sync.onAction(action("heating", "set", null)), "set needs a value");
    }

    @Test
    public void limitsModesColoursIconsAndTheirCommands() {
        var light = new org.openhab.core.library.items.ColorItem("Lamp");
        light.setState(new HSBType("35,100,80"));
        light.setCategory("lightbulb");
        NumberItem setpoint = new NumberItem("Number:Temperature", "Setpoint", UNITS);
        setpoint.setState(new QuantityType<>("21 °C"));
        setpoint.setStateDescriptionService((name, locale) -> org.openhab.core.types.StateDescriptionFragmentBuilder
                .create().withMinimum(new java.math.BigDecimal(7)).withMaximum(new java.math.BigDecimal(30))
                .withStep(new java.math.BigDecimal("0.5")).build().toStateDescription());
        StringItem mode = new StringItem("Mode");
        mode.setState(new StringType("heat"));
        mode.setStateDescriptionService(
                (name, locale) -> org.openhab.core.types.StateDescriptionFragmentBuilder.create()
                        .withOptions(List.of(new org.openhab.core.types.StateOption("off", "Aus"),
                                new org.openhab.core.types.StateOption("heat", "Heizen")))
                        .build().toStateDescription());
        RollershutterItem shutter = new RollershutterItem("Shutter2");
        shutter.setState(new PercentType(40));
        var volume = new org.openhab.core.library.items.DimmerItem("Volume");
        volume.setState(new PercentType(30));
        for (Item item : List.of(light, setpoint, mode, shutter, volume)) {
            items.put(item.getName(), item);
        }
        device.layout = JsonParser
                .parseString(
                        """
                                {"pages": [{"id": "home", "widgets": [
                                  {"id": "lamp", "type": "light", "source": {"openhab": "Lamp"}},
                                  {"id": "heat", "type": "thermostat", "col": 1, "source": {"openhab": {"target": "Setpoint", "mode": "Mode"}}},
                                  {"id": "shutter", "type": "cover", "col": 2, "source": {"openhab": "Shutter2"}},
                                  {"id": "radio", "type": "media", "col": 3, "source": {"openhab": {"volume": "Volume"}}}
                                ]}], "version": 9}
                                """)
                .getAsJsonObject();
        device.requests = true;
        DisplaySync sync = sync("");
        sync.connected(device);
        sync.handleRequest(request("connect", 9, "[\"lamp\", \"heat\"]", "[]"));
        JsonObject lamp = device.lastValues().getAsJsonObject("lamp");
        assertEquals("on", lamp.get("state").getAsString());
        assertEquals(80, lamp.getAsJsonObject("attrs").get("brightness").getAsInt());
        assertEquals("#ff9500", lamp.getAsJsonObject("attrs").get("color").getAsString(), "colour at full brightness");
        assertEquals("mdi:lightbulb", lamp.get("icon").getAsString(), "icon of the category");
        JsonObject heat = device.lastValues().getAsJsonObject("heat").getAsJsonObject("attrs");
        assertEquals(JsonParser.parseString(
                "{\"target\": 21, \"min\": 7, \"max\": 30, \"step\": 0.5, \"mode\": \"heat\", \"modes\": \"off,heat\"}"),
                heat);

        assertTrue(sync.onAction(action("heat", "mode", null, "off")));
        assertTrue(sync.onAction(action("lamp", "color", null, "#ff0000")));
        assertTrue(sync.onAction(action("shutter", "set", 25.0, null)));
        assertTrue(sync.onAction(action("radio", "set", 80.0, null)));
        assertEquals(List.of("Mode=off", "Lamp=0.000,100,100", "Shutter2=75", "Volume=80"), commands,
                "a position of 25 % open is 75 % on a Rollershutter");
        assertFalse(sync.onAction(action("lamp", "color", null, "red")), "colours as #rrggbb");
    }

    @Test
    public void itemsShortFormPerField() {
        JsonObject layout = DisplaySync.normalize(JsonParser.parseString("""
                {"pages": [{"id": "home", "widgets": [{"id": "room", "type": "climate",
                  "items": {"temperature": "T", "humidity": "H"}}]}]}
                """).getAsJsonObject());
        JsonObject room = DisplaySync.widgets(layout).get(0);
        assertEquals(JsonParser.parseString("{\"openhab\": {\"temperature\": \"T\", \"humidity\": \"H\"}}"),
                room.get("source"));
        // merged with Home Assistant's source of the same widget
        JsonObject current = JsonParser.parseString("""
                {"pages": [{"id": "home", "widgets": [{"id": "room", "type": "climate",
                  "source": {"homeassistant": "climate.room", "openhab": "Old"}}]}]}
                """).getAsJsonObject();
        JsonObject merged = DisplaySync.mergeSources(layout, current);
        assertEquals(JsonParser.parseString(
                "{\"homeassistant\": \"climate.room\", \"openhab\": {\"temperature\": \"T\", \"humidity\": \"H\"}}"),
                DisplaySync.widgets(merged).get(0).get("source"));
    }

    @Test
    public void commandsPerItemType() {
        desk.setState(OnOffType.OFF);
        assertEquals(OnOffType.ON, DisplaySync.command(desk, "toggle"));
        blind.setState(new PercentType(100));
        assertEquals(UpDownType.UP, DisplaySync.command(blind, "toggle"));
        assertNull(DisplaySync.command(note, "toggle"), "a string item cannot be toggled");
        assertNull(DisplaySync.command(note, "press"));
        Command press = DisplaySync.command(scene, "press");
        assertEquals(OnOffType.ON, press);
    }

    @Test
    public void formatting() {
        assertArrayEquals(new String[] { "–", "" }, DisplaySync.format(UnDefType.UNDEF));
        assertArrayEquals(new String[] { "21.5", "°C" }, DisplaySync.format(new QuantityType<>("21.50 °C")));
        assertArrayEquals(new String[] { "1200", "W" }, DisplaySync.format(new QuantityType<>("1.2E3 W")));
        assertArrayEquals(new String[] { "open", "" }, DisplaySync.format(OpenClosedType.OPEN));
        assertArrayEquals(new String[] { "ON", "" }, DisplaySync.format(new HSBType("120,100,50")));
        assertArrayEquals(new String[] { "OFF", "" }, DisplaySync.format(HSBType.BLACK));

        String clipped = DisplaySync.clip("ä".repeat(40), 63);
        assertTrue(clipped.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 63);
        assertTrue(clipped.endsWith("…"));
        assertFalse(clipped.contains("�"));
        assertEquals("21.5", DisplaySync.clip("21.5", 63));
    }

    // ------------------------------------------------------------------
    // Layout editor
    // ------------------------------------------------------------------
    @Test
    public void editorGetsTheLayoutOfTheDeviceAndTheCatalog() {
        DisplaySync sync = sync("");
        assertThrows(IllegalStateException.class, sync::editorData, "not connected yet");
        sync.connected(device);
        device.layout.getAsJsonArray("pages").get(0).getAsJsonObject().addProperty("title", "Changed in HA");
        device.layout.addProperty("version", 7);

        JsonObject data = sync.editorData();
        assertEquals(7, data.get("version").getAsLong(), "read again from the device");
        assertFalse(data.getAsJsonObject("layout").has("version"));
        assertEquals("Changed in HA", data.getAsJsonObject("layout").getAsJsonArray("pages").get(0).getAsJsonObject()
                .get("title").getAsString());
        assertEquals(8, data.getAsJsonObject("info").get("max_grid").getAsInt());
        assertEquals("lcd", data.getAsJsonObject("info").get("kind").getAsString());
        JsonObject widgets = data.getAsJsonObject("widgets");
        assertEquals("clock", widgets.keySet().iterator().next(), "in the order of the firmware");
        assertEquals(DisplaySync.TYPES.size(), widgets.size());
        assertTrue(widgets.getAsJsonObject("light").getAsJsonArray("controls").toString().contains("toggle"));
        assertEquals(3, data.getAsJsonArray("actions").size());
    }

    @Test
    public void editorWritesWithTheOtherSourcesAndIconsKept() throws Exception {
        DisplaySync sync = sync("");
        sync.connected(device);
        JsonObject edited = sync.editorData().getAsJsonObject("layout");
        JsonObject desk = DisplaySync.widgets(edited).get(1);
        desk.addProperty("icon", "mdi:lamp");
        desk.addProperty("label", "Schreibtisch");
        desk.add("source", JsonParser.parseString("{\"openhab\": \"Desk_Light\"}"));

        JsonObject stored = sync.writeEdited(edited, 1L);
        assertEquals(stored, device.layout);
        assertEquals(DisplaySync.version(stored), stored.get("version").getAsLong());
        JsonObject onDevice = device.widget("desk");
        assertEquals("mdi:lamp", onDevice.get("icon").getAsString(), "icons are part of the layout");
        assertEquals("Schreibtisch", onDevice.get("label").getAsString());
        assertEquals("light.desk", DisplaySync.source(onDevice, "homeassistant"), "Home Assistant source kept");
        assertEquals("switch.x", DisplaySync.source(device.widget("ha_only"), "homeassistant"));

        // the icon of the layout is not covered by the one of the item category
        DisplaySync.widgets(edited).get(2).addProperty("icon", "mdi:thermometer-lines");
        temp.setCategory("temperature");
        sync.writeEdited(edited, stored.get("version").getAsLong());
        sync.handleRequest(JsonParser.parseString("{\"widgets\": [\"temp\"], \"watch\": []}").getAsJsonObject());
        assertFalse(device.lastValues().getAsJsonObject("temp").has("icon"));

        // taps use the new layout at once
        assertTrue(sync
                .onAction(JsonParser.parseString("{\"widget\": \"desk\", \"action\": \"toggle\"}").getAsJsonObject()));
    }

    @Test
    public void editorDoesNotOverwriteChangesOfOtherSystems() {
        DisplaySync sync = sync("");
        sync.connected(device);
        JsonObject data = sync.editorData();
        long version = data.get("version").getAsLong();
        device.layout.addProperty("version", version + 1); // Home Assistant wrote in the meantime
        long before = device.count("Display.SetLayout");

        assertThrows(DisplaySync.LayoutChangedException.class,
                () -> sync.writeEdited(data.getAsJsonObject("layout"), version));
        assertEquals(before, device.count("Display.SetLayout"), "nothing written");
    }

    @Test
    public void editorRejectsIncompleteLayouts() {
        DisplaySync sync = sync("");
        sync.connected(device);
        assertThrows(DisplaySync.InvalidLayoutException.class,
                () -> sync.writeEdited(JsonParser.parseString("{\"pages\": []}").getAsJsonObject(), null));
        assertThrows(DisplaySync.InvalidLayoutException.class,
                () -> sync.writeEdited(JsonParser
                        .parseString("{\"pages\": [{\"id\": \"a\", \"widgets\": [{\"id\": \"x\"}, {\"id\": \"x\"}]}]}")
                        .getAsJsonObject(), null));
    }

    @Test
    public void textsCutToTheBytesOfTheDevice() {
        String umlauts = "Ä".repeat(30); // 60 bytes
        JsonObject layout = JsonParser.parseString("{\"pages\": [{\"id\": \"p\", \"title\": \"" + umlauts
                + "\", \"widgets\": [{\"id\": \"w\", \"label\": \"" + umlauts + "\", \"text\": \"" + umlauts + umlauts
                + "\"}]}]}").getAsJsonObject();
        JsonObject clean = DisplaySync.editedLayout(layout);
        JsonObject page = clean.getAsJsonArray("pages").get(0).getAsJsonObject();
        assertEquals("Ä".repeat(19), page.get("title").getAsString(), "39 bytes: no half character");
        JsonObject widget = DisplaySync.widgets(clean).get(0);
        assertEquals("Ä".repeat(19), widget.get("label").getAsString());
        assertEquals("Ä".repeat(31), widget.get("text").getAsString());
        assertEquals("a😀", DisplaySync.clipBytes("a😀b", 5));
        assertEquals("a", DisplaySync.clipBytes("a😀", 4));
    }
}
