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

import com.google.gson.JsonArray;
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

    private static final String CONFIG = """
            {"home": "home", "pages": [
              {"id": "home", "title": "Office", "grid": {"cols": 4, "rows": 3}, "widgets": [
                {"id": "clock", "type": "clock", "col": 0, "row": 0, "col_span": 2, "row_span": 2},
                {"id": "desk", "type": "tile", "label": "Desk", "col": 2, "row": 0, "action": "toggle", "item": "Desk_Light"},
                {"id": "temp", "type": "sensor", "label": "Temperature", "col": 3, "row": 0, "item": "Office_Temp"},
                {"id": "focus", "type": "button", "label": "Focus", "col": 2, "row": 1, "action": "press", "item": "Scene_Focus"},
                {"id": "blind", "type": "tile", "label": "Blind", "col": 3, "row": 1, "action": "toggle", "item": "Blind"},
                {"id": "note", "type": "text", "col": 0, "row": 2, "col_span": 2, "item": "Note"}
              ]}
            ]}
            """;

    /** Fake device: answers Display.* like the firmware and records the calls */
    private static class FakeDevice implements DisplaySync.Rpc {
        final List<String> methods = new ArrayList<>();
        final List<JsonObject> params = new ArrayList<>();
        long layoutVersion;
        boolean display = true;

        @Override
        public JsonElement call(String method, @Nullable JsonObject p) throws Exception {
            if (!display) {
                throw new WbSmarthomeClient.RpcException(-32601, "method not found");
            }
            methods.add(method);
            params.add(p != null ? p : new JsonObject());
            JsonObject result = new JsonObject();
            switch (method) {
                case "Display.GetInfo" -> result.addProperty("layout_version", layoutVersion);
                case "Display.SetLayout" -> layoutVersion = p.getAsJsonObject("layout").get("version").getAsLong();
                case "Display.SetValues" -> result.addProperty("applied", p.getAsJsonArray("values").size());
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
    }

    private final Map<String, Item> items = new HashMap<>();
    private final List<String> commands = new ArrayList<>();
    private final FakeDevice device = new FakeDevice();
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
    }

    @AfterEach
    public void tearDown() {
        scheduler.shutdownNow();
    }

    private DisplaySync sync(String config) {
        return new DisplaySync("test", config, items::get, (name, command) -> commands.add(name + "=" + command),
                scheduler);
    }

    @Test
    public void layoutWithoutItemsAndStableVersion() {
        JsonObject layout = DisplaySync.deviceLayout(JsonParser.parseString(CONFIG).getAsJsonObject());
        JsonArray widgets = layout.getAsJsonArray("pages").get(0).getAsJsonObject().getAsJsonArray("widgets");
        assertEquals(6, widgets.size());
        widgets.forEach(w -> assertFalse(w.getAsJsonObject().has("item"), "the device never sees the items"));
        assertEquals("toggle", widgets.get(1).getAsJsonObject().get("action").getAsString());

        // the version follows the content, not the order of keys or the items
        JsonObject other = JsonParser.parseString(CONFIG.replace("\"Desk_Light\"", "\"Other_Light\""))
                .getAsJsonObject();
        JsonElement home = other.remove("home");
        other.add("home", home); // now after "pages"
        assertEquals("pages", other.keySet().iterator().next());
        assertEquals(layout.get("version").getAsLong(), DisplaySync.deviceLayout(other).get("version").getAsLong());
        JsonObject changed = JsonParser.parseString(CONFIG.replace("\"Desk\"", "\"Lamp\"")).getAsJsonObject();
        assertNotEquals(layout.get("version").getAsLong(),
                DisplaySync.deviceLayout(changed).get("version").getAsLong());
    }

    @Test
    public void invalidConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> sync("{pages: ["));
        assertThrows(IllegalArgumentException.class, () -> sync("[1, 2]"));
        assertNull(sync("  ").layout());
    }

    @Test
    public void connectSendsLayoutOnceAndAllValues() {
        DisplaySync sync = sync(CONFIG);
        sync.connected(device);
        assertTrue(sync.isDisplay());
        assertEquals(List.of("Display.GetInfo", "Display.SetLayout", "Display.SetValues"), device.methods);

        JsonObject values = device.lastValues();
        assertEquals("ON", values.getAsJsonObject("desk").get("state").getAsString());
        assertEquals("21.5", values.getAsJsonObject("temp").get("state").getAsString());
        assertEquals("0", values.getAsJsonObject("blind").get("state").getAsString());
        assertEquals("%", values.getAsJsonObject("blind").get("unit").getAsString());
        assertEquals("Fenster zu", values.getAsJsonObject("note").get("state").getAsString());
        assertFalse(values.has("focus"), "buttons show no value");
        assertFalse(values.has("clock"));

        // reconnect: same version on the device, values only
        sync.connected(device);
        assertEquals(1, device.count("Display.SetLayout"));
        assertEquals(2, device.count("Display.SetValues"));
    }

    @Test
    public void deviceWithoutDisplay() {
        device.display = false;
        DisplaySync sync = sync(CONFIG);
        sync.connected(device);
        assertFalse(sync.isDisplay());
        sync.itemChanged("Desk_Light");
        assertTrue(device.methods.isEmpty());
    }

    @Test
    public void changesAreSentTogether() throws InterruptedException {
        DisplaySync sync = sync(CONFIG);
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

    @Test
    public void tapsSendOnlyConfiguredCommands() {
        DisplaySync sync = sync(CONFIG);
        assertTrue(sync.onEvent("display_action", "toggle", "desk"));
        assertTrue(sync.onEvent("display_action", "press", "focus"));
        assertTrue(sync.onEvent("display_action", "toggle", "blind"));
        assertEquals(List.of("Desk_Light=OFF", "Scene_Focus=ON", "Blind=DOWN"), commands);

        assertFalse(sync.onEvent("display_action", "press", "desk"), "desk is a toggle");
        assertFalse(sync.onEvent("display_action", "toggle", "temp"), "sensor without action");
        assertFalse(sync.onEvent("display_action", "toggle", "unknown"));
        assertFalse(sync.onEvent("display_action", "toggle", null));
        assertFalse(sync.onEvent("remote", "toggle", "desk"), "other event entities");
        assertEquals(3, commands.size());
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
}
