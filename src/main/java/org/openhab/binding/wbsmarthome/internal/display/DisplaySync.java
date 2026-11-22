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

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.zip.CRC32;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.items.Item;
import org.openhab.core.library.types.DateTimeType;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.HSBType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.OpenClosedType;
import org.openhab.core.library.types.PercentType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.UpDownType;
import org.openhab.core.types.Command;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/**
 * Displays (Tegulo): layout, values and taps between openHAB and the device.
 *
 * <p>
 * The thing parameter {@code displayLayout} is a layout of pages and widgets as the device knows it, plus an
 * {@code item} per widget. The device only gets the layout without the items; the binding sends the states of the
 * items as widget values and sends a command to the item when its widget is tapped (event entity
 * {@code display_action}, value = widget id). Nothing else can be triggered from the device.
 *
 * <p>
 * Without OSGi: the handler passes the RPC call, the item lookup and the command publisher in, so it can be tested
 * on its own.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public class DisplaySync {

    public static final String DISPLAY_ACTION_ENTITY = "display_action";
    static final String NO_VALUE = "–";
    static final int MAX_STATE_BYTES = 63;
    static final int MAX_UNIT_BYTES = 11;
    private static final long DEBOUNCE_MS = 300;
    private static final List<String> PAGE_KEYS = List.of("id", "title", "nav", "grid");
    private static final List<String> WIDGET_KEYS = List.of("id", "type", "label", "col", "row", "col_span", "row_span",
            "action", "target_page", "text");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("dd.MM. HH:mm");

    /** JSON-RPC call of the device client */
    @FunctionalInterface
    public interface Rpc {
        JsonElement call(String method, @Nullable JsonObject params) throws Exception;
    }

    private final Logger logger = LoggerFactory.getLogger(DisplaySync.class);
    private final String name;
    private final Function<String, @Nullable Item> items;
    private final BiConsumer<String, Command> sendCommand;
    private final ScheduledExecutorService scheduler;

    private final @Nullable JsonObject layout;
    /** widget id -> widget of the configuration (with "item") */
    private final Map<String, JsonObject> widgets = new LinkedHashMap<>();
    /** item name -> ids of the widgets that show it */
    private final Map<String, List<String>> byItem = new HashMap<>();

    private final Set<String> pending = new LinkedHashSet<>();
    private @Nullable ScheduledFuture<?> flushJob;
    private volatile @Nullable Rpc rpc;
    private volatile boolean display;

    /**
     * @param name for log messages (host of the device)
     * @param configText the thing parameter displayLayout, empty: no layout (the device keeps its own)
     * @throws IllegalArgumentException if the text is not a JSON object
     */
    public DisplaySync(String name, String configText, Function<String, @Nullable Item> items,
            BiConsumer<String, Command> sendCommand, ScheduledExecutorService scheduler) {
        this.name = name;
        this.items = items;
        this.sendCommand = sendCommand;
        this.scheduler = scheduler;
        JsonObject parsed = null;
        if (!configText.isBlank()) {
            try {
                JsonElement json = JsonParser.parseString(configText);
                if (!json.isJsonObject()) {
                    throw new IllegalArgumentException("displayLayout must be a JSON object");
                }
                parsed = json.getAsJsonObject();
            } catch (JsonParseException e) {
                throw new IllegalArgumentException("displayLayout is not valid JSON: " + e.getMessage(), e);
            }
        }
        this.layout = parsed != null ? deviceLayout(parsed) : null;
        if (parsed != null) {
            for (JsonObject widget : widgets(parsed)) {
                String id = string(widget, "id");
                if (id == null) {
                    continue;
                }
                widgets.put(id, widget);
                String item = string(widget, "item");
                String type = string(widget, "type");
                if (item != null && !"clock".equals(type) && !"button".equals(type)) {
                    byItem.computeIfAbsent(item, k -> new ArrayList<>()).add(id);
                }
            }
        }
    }

    public boolean isDisplay() {
        return display;
    }

    /** Items whose changes matter (for the event subscriber) */
    public Set<String> items() {
        return byItem.keySet();
    }

    // ------------------------------------------------------------------
    // Layout
    // ------------------------------------------------------------------
    static List<JsonObject> widgets(JsonObject layout) {
        List<JsonObject> result = new ArrayList<>();
        JsonElement pages = layout.get("pages");
        if (pages != null && pages.isJsonArray()) {
            for (JsonElement page : pages.getAsJsonArray()) {
                JsonElement list = page.isJsonObject() ? page.getAsJsonObject().get("widgets") : null;
                if (list != null && list.isJsonArray()) {
                    for (JsonElement w : list.getAsJsonArray()) {
                        if (w.isJsonObject()) {
                            result.add(w.getAsJsonObject());
                        }
                    }
                }
            }
        }
        return result;
    }

    /** The layout for the device: without the binding's own keys ("item"), with a version of the content. */
    static JsonObject deviceLayout(JsonObject config) {
        JsonObject result = new JsonObject();
        JsonArray pages = new JsonArray();
        JsonElement source = config.get("pages");
        if (source != null && source.isJsonArray()) {
            for (JsonElement p : source.getAsJsonArray()) {
                if (!p.isJsonObject()) {
                    continue;
                }
                JsonObject page = p.getAsJsonObject();
                JsonObject out = copyKeys(page, PAGE_KEYS);
                JsonArray outWidgets = new JsonArray();
                JsonElement list = page.get("widgets");
                if (list != null && list.isJsonArray()) {
                    for (JsonElement w : list.getAsJsonArray()) {
                        if (w.isJsonObject()) {
                            outWidgets.add(copyKeys(w.getAsJsonObject(), WIDGET_KEYS));
                        }
                    }
                }
                out.add("widgets", outWidgets);
                pages.add(out);
            }
        }
        result.add("pages", pages);
        JsonElement home = config.get("home");
        if (home != null) {
            result.add("home", home.deepCopy());
        }
        result.addProperty("version", version(result));
        return result;
    }

    private static JsonObject copyKeys(JsonObject from, List<String> keys) {
        JsonObject to = new JsonObject();
        for (String key : keys) {
            JsonElement value = from.get(key);
            if (value != null) {
                to.add(key, value.deepCopy());
            }
        }
        return to;
    }

    /** CRC-32 of the content with sorted keys, without "version" (changes with the layout only) */
    static long version(JsonObject layout) {
        JsonObject content = layout.deepCopy();
        content.remove("version");
        CRC32 crc = new CRC32();
        crc.update(new Gson().toJson(sorted(content)).getBytes(StandardCharsets.UTF_8));
        return crc.getValue() & 0x7FFFFFFFL;
    }

    private static JsonElement sorted(JsonElement element) {
        if (element.isJsonObject()) {
            TreeMap<String, JsonElement> map = new TreeMap<>();
            element.getAsJsonObject().entrySet().forEach(e -> map.put(e.getKey(), sorted(e.getValue())));
            JsonObject result = new JsonObject();
            map.forEach(result::add);
            return result;
        }
        if (element.isJsonArray()) {
            JsonArray result = new JsonArray();
            element.getAsJsonArray().forEach(e -> result.add(sorted(e)));
            return result;
        }
        return element;
    }

    // ------------------------------------------------------------------
    // Values
    // ------------------------------------------------------------------
    /** Text and unit of a widget value for an item state */
    static String[] format(State state) {
        if (state instanceof UnDefType) {
            return new String[] { NO_VALUE, "" };
        }
        if (state instanceof HSBType hsb) {
            return new String[] { hsb.as(OnOffType.class) == OnOffType.ON ? "ON" : "OFF", "" };
        }
        if (state instanceof OnOffType onOff) {
            return new String[] { onOff == OnOffType.ON ? "ON" : "OFF", "" };
        }
        if (state instanceof OpenClosedType openClosed) {
            return new String[] { openClosed == OpenClosedType.OPEN ? "open" : "closed", "" };
        }
        if (state instanceof QuantityType<?> quantity) {
            return new String[] { plain(quantity.toBigDecimal()), quantity.getUnit().toString() };
        }
        if (state instanceof PercentType percent) {
            return new String[] { plain(percent.toBigDecimal()), "%" };
        }
        if (state instanceof DecimalType decimal) {
            return new String[] { plain(decimal.toBigDecimal()), "" };
        }
        if (state instanceof DateTimeType dateTime) {
            return new String[] { dateTime.getZonedDateTime().format(DATE_TIME), "" };
        }
        return new String[] { state.toFullString(), "" };
    }

    private static String plain(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return (stripped.scale() < 0 ? stripped.setScale(0) : stripped).toPlainString();
    }

    /** Values longer than the device keeps are cut, with an ellipsis */
    static String clip(String text, int maxBytes) {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        if (raw.length <= maxBytes) {
            return text;
        }
        String cut = new String(raw, 0, maxBytes - 3, StandardCharsets.UTF_8);
        // a cut multi-byte character decodes to U+FFFD: drop it
        cut = cut.replaceAll("�+$", "");
        return cut + "…";
    }

    private JsonObject value(String widgetId) {
        JsonObject widget = widgets.get(widgetId);
        String itemName = widget != null ? string(widget, "item") : null;
        Item item = itemName != null ? items.apply(itemName) : null;
        String[] text = format(item != null ? item.getState() : UnDefType.UNDEF);
        JsonObject value = new JsonObject();
        value.addProperty("widget", widgetId);
        value.addProperty("state", clip(text[0], MAX_STATE_BYTES));
        value.addProperty("unit", clip(text[1], MAX_UNIT_BYTES));
        return value;
    }

    // ------------------------------------------------------------------
    // Synchronisation
    // ------------------------------------------------------------------
    /**
     * After every (re)connect or wake-up: layout if the device has another version, then all values. Blocks: call
     * it from the scheduler.
     */
    public void connected(Rpc rpc) {
        this.rpc = rpc;
        JsonObject info;
        try {
            JsonElement result = rpc.call("Display.GetInfo", null);
            info = result.isJsonObject() ? result.getAsJsonObject() : new JsonObject();
        } catch (Exception e) {
            display = false;
            if (!isMethodNotFound(e)) {
                logger.debug("{}: Display.GetInfo failed: {}", name, e.getMessage());
            }
            return;
        }
        display = true;
        JsonObject l = layout;
        if (l == null) {
            return;
        }
        try {
            JsonElement current = info.get("layout_version");
            if (current == null || current.getAsLong() != l.get("version").getAsLong()) {
                JsonObject params = new JsonObject();
                params.add("layout", l);
                rpc.call("Display.SetLayout", params);
                logger.debug("{}: layout version {} sent", name, l.get("version"));
            }
            List<String> all = new ArrayList<>();
            byItem.values().forEach(all::addAll);
            send(rpc, all);
        } catch (Exception e) {
            logger.warn("{}: display not updated: {}", name, e.getMessage());
        }
    }

    private static boolean isMethodNotFound(Exception e) {
        return e instanceof org.openhab.binding.wbsmarthome.internal.api.WbSmarthomeClient.RpcException rpc
                && rpc.code == -32601;
    }

    private void send(Rpc rpc, List<String> widgetIds) throws Exception {
        if (widgetIds.isEmpty()) {
            return;
        }
        JsonArray values = new JsonArray();
        widgetIds.forEach(id -> values.add(value(id)));
        JsonObject params = new JsonObject();
        params.add("values", values);
        rpc.call("Display.SetValues", params);
    }

    /** An item changed (event subscriber): its widgets are sent after a short pause, together with other changes. */
    public void itemChanged(String itemName) {
        List<String> ids = byItem.get(itemName);
        if (ids == null || !display) {
            return;
        }
        synchronized (pending) {
            pending.addAll(ids);
            if (flushJob == null) {
                flushJob = scheduler.schedule(this::flush, DEBOUNCE_MS, TimeUnit.MILLISECONDS);
            }
        }
    }

    void flush() {
        List<String> ids;
        synchronized (pending) {
            flushJob = null;
            ids = new ArrayList<>(pending);
            pending.clear();
        }
        Rpc r = rpc;
        if (r == null || ids.isEmpty()) {
            return;
        }
        try {
            send(r, ids);
        } catch (Exception e) {
            logger.debug("{}: values not sent ({}), sent again on reconnect", name, e.getMessage());
        }
    }

    public void dispose() {
        synchronized (pending) {
            ScheduledFuture<?> job = flushJob;
            if (job != null) {
                job.cancel(false);
            }
            flushJob = null;
            pending.clear();
        }
        rpc = null;
    }

    // ------------------------------------------------------------------
    // Taps
    // ------------------------------------------------------------------
    /** NotifyEvent of the device. @return true if it was a tap on a configured widget */
    public boolean onEvent(String entityId, String event, @Nullable String value) {
        if (!DISPLAY_ACTION_ENTITY.equals(entityId) || value == null) {
            return false;
        }
        JsonObject widget = widgets.get(value);
        String itemName = widget != null ? string(widget, "item") : null;
        if (widget == null || itemName == null || !event.equals(string(widget, "action"))) {
            logger.debug("{}: ignoring {} on widget {}", name, event, value);
            return false;
        }
        Item item = items.apply(itemName);
        if (item == null) {
            logger.debug("{}: item {} of widget {} not found", name, itemName, value);
            return false;
        }
        Command command = command(item, event);
        if (command == null) {
            logger.debug("{}: item {} does not accept {}", name, itemName, event);
            return false;
        }
        sendCommand.accept(itemName, command);
        return true;
    }

    /** The command for a tap: toggle switches the state, press sends ON. */
    static @Nullable Command command(Item item, String event) {
        List<Class<? extends Command>> accepted = item.getAcceptedCommandTypes();
        State state = item.getState();
        if ("toggle".equals(event)) {
            if (accepted.contains(OnOffType.class)) {
                OnOffType current = state.as(OnOffType.class);
                return current == OnOffType.ON ? OnOffType.OFF : OnOffType.ON;
            }
            if (accepted.contains(UpDownType.class)) {
                PercentType position = state.as(PercentType.class);
                return position != null && position.intValue() < 100 ? UpDownType.DOWN : UpDownType.UP;
            }
            return null;
        }
        if ("press".equals(event) && accepted.contains(OnOffType.class)) {
            return OnOffType.ON;
        }
        return null;
    }

    private static @Nullable String string(JsonObject obj, String key) {
        JsonElement value = obj.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    /** For tests and logs */
    @Nullable
    JsonObject layout() {
        return layout;
    }
}
