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
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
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
 * The device stores the layout, including the data source of every widget per smart home system
 * ({@code "source": {"openhab": "Desk_Light", "homeassistant": "light.desk"}}). The binding reads it on every
 * connect (Display.GetLayout), sends the states of the openHAB items in it and sends a command to the item when its
 * widget is tapped (event entity {@code display_action}, value = widget id). Nothing else can be triggered from the
 * device.
 *
 * <p>
 * The thing parameter {@code displayLayout} is only a way to edit the layout (with {@code "item"} as short form of
 * the openHAB source): it is written to the device when it changed since it was last written, keeping the sources of
 * other systems. Afterwards the device stays the place of the configuration, also when another system changes it.
 *
 * <p>
 * Without OSGi: the handler passes the RPC call, the item lookup, the command publisher and the storage of the last
 * written version in, so it can be tested on its own.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public class DisplaySync {

    public static final String DISPLAY_ACTION_ENTITY = "display_action";
    public static final String SOURCE_SYSTEM = "openhab";
    static final String NO_VALUE = "–";
    static final int MAX_STATE_BYTES = 63;
    static final int MAX_UNIT_BYTES = 11;
    private static final long DEBOUNCE_MS = 300;
    /** All values every minute, at most a third of the age after which the device greys a value out */
    static final int REFRESH_SECONDS = 60;
    static final int VALUE_MAX_AGE_S = 180;
    private static final List<String> PAGE_KEYS = List.of("id", "title", "nav", "grid");
    private static final List<String> WIDGET_KEYS = List.of("id", "type", "label", "col", "row", "col_span", "row_span",
            "action", "target_page", "text", "source");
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
    private final Supplier<@Nullable String> writtenVersion;
    private final Consumer<String> storeWrittenVersion;

    /** The parameter as layout (sources of openHAB only), null: not set */
    private final @Nullable JsonObject edited;
    /** The layout on the device (Display.GetLayout) */
    private volatile @Nullable JsonObject layout;
    /** widget id -> widget of the layout on the device */
    private volatile Map<String, JsonObject> widgets = Map.of();
    /** item name -> ids of the widgets that show it */
    private volatile Map<String, List<String>> byItem = Map.of();

    private final Set<String> pending = new LinkedHashSet<>();
    private @Nullable ScheduledFuture<?> flushJob;
    private @Nullable ScheduledFuture<?> refreshJob;
    private volatile @Nullable Rpc rpc;
    private volatile boolean display;

    /**
     * @param name for log messages (host of the device)
     * @param configText the thing parameter displayLayout, empty: the binding never writes the layout
     * @param writtenVersion version of the parameter that was last written to the device (null: never)
     * @param storeWrittenVersion keeps it across restarts
     * @throws IllegalArgumentException if the text is not a JSON object
     */
    public DisplaySync(String name, String configText, Function<String, @Nullable Item> items,
            BiConsumer<String, Command> sendCommand, ScheduledExecutorService scheduler,
            Supplier<@Nullable String> writtenVersion, Consumer<String> storeWrittenVersion) {
        this.name = name;
        this.items = items;
        this.sendCommand = sendCommand;
        this.scheduler = scheduler;
        this.writtenVersion = writtenVersion;
        this.storeWrittenVersion = storeWrittenVersion;
        JsonObject parsed = null;
        if (!configText.isBlank()) {
            try {
                JsonElement json = JsonParser.parseString(configText);
                if (!json.isJsonObject()) {
                    throw new IllegalArgumentException("displayLayout must be a JSON object");
                }
                parsed = normalize(json.getAsJsonObject());
            } catch (JsonParseException e) {
                throw new IllegalArgumentException("displayLayout is not valid JSON: " + e.getMessage(), e);
            }
        }
        this.edited = parsed;
    }

    public boolean isDisplay() {
        return display;
    }

    /** Items whose changes matter (for the event subscriber) */
    public Set<String> items() {
        return byItem.keySet();
    }

    private void index(@Nullable JsonObject current) {
        Map<String, JsonObject> w = new LinkedHashMap<>();
        Map<String, List<String>> b = new HashMap<>();
        if (current != null) {
            for (JsonObject widget : widgets(current)) {
                String id = string(widget, "id");
                if (id == null) {
                    continue;
                }
                w.put(id, widget);
                String item = source(widget, SOURCE_SYSTEM);
                String type = string(widget, "type");
                if (item != null && !"clock".equals(type) && !"button".equals(type)) {
                    b.computeIfAbsent(item, k -> new ArrayList<>()).add(id);
                }
            }
        }
        layout = current;
        widgets = w;
        byItem = b;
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

    /** The layout for the device: only the keys it stores, with a version of the content. */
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

    /** {@code "item"} of a widget (short form of the parameter) becomes its openHAB source. */
    static JsonObject normalize(JsonObject config) {
        JsonObject result = config.deepCopy();
        for (JsonObject widget : widgets(result)) {
            JsonElement item = widget.remove("item");
            if (item != null && item.isJsonPrimitive()) {
                JsonElement source = widget.get("source");
                JsonObject sources = source != null && source.isJsonObject() ? source.getAsJsonObject()
                        : new JsonObject();
                sources.add(SOURCE_SYSTEM, item);
                widget.add("source", sources);
            }
        }
        return result;
    }

    static @Nullable String source(JsonObject widget, String system) {
        JsonElement source = widget.get("source");
        if (source == null || !source.isJsonObject()) {
            return null;
        }
        JsonElement ref = source.getAsJsonObject().get(system);
        return ref != null && ref.isJsonPrimitive() ? ref.getAsString() : null;
    }

    /**
     * The edited layout with the sources of the other systems taken from the layout on the device, for widgets with
     * the same id, so Home Assistant and openHAB can share a display.
     */
    static JsonObject mergeSources(JsonObject edited, @Nullable JsonObject current) {
        JsonObject result = edited.deepCopy();
        Map<String, JsonObject> old = new HashMap<>();
        if (current != null) {
            for (JsonObject widget : widgets(current)) {
                String id = string(widget, "id");
                if (id != null) {
                    old.put(id, widget);
                }
            }
        }
        for (JsonObject widget : widgets(result)) {
            JsonObject previous = old.get(string(widget, "id"));
            JsonElement previousSource = previous != null ? previous.get("source") : null;
            if (previousSource == null || !previousSource.isJsonObject()) {
                continue;
            }
            JsonObject sources = new JsonObject();
            previousSource.getAsJsonObject().entrySet().stream().filter(e -> !SOURCE_SYSTEM.equals(e.getKey()))
                    .forEach(e -> sources.add(e.getKey(), e.getValue()));
            String mine = source(widget, SOURCE_SYSTEM);
            if (mine != null) {
                sources.addProperty(SOURCE_SYSTEM, mine);
            }
            if (sources.size() > 0) {
                widget.add("source", sources);
            }
        }
        return result;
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
        String itemName = widget != null ? source(widget, SOURCE_SYSTEM) : null;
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
     * After every (re)connect or wake-up: read the layout from the device, write the parameter if it changed since it
     * was last written, then send the values of the openHAB items. Blocks: call it from the scheduler.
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
        try {
            JsonElement result = rpc.call("Display.GetLayout", null);
            JsonElement current = result.isJsonObject() ? result.getAsJsonObject().get("layout") : null;
            JsonObject onDevice = current != null && current.isJsonObject() && current.getAsJsonObject().has("pages")
                    ? current.getAsJsonObject()
                    : null;
            JsonObject e = edited;
            if (e != null) {
                String version = Long.toString(version(deviceLayout(e)));
                if (!version.equals(writtenVersion.get())) {
                    JsonObject stored = deviceLayout(mergeSources(e, onDevice));
                    JsonObject params = new JsonObject();
                    params.add("layout", stored);
                    rpc.call("Display.SetLayout", params);
                    storeWrittenVersion.accept(version);
                    onDevice = stored;
                    logger.debug("{}: displayLayout written to the device", name);
                }
            }
            index(onDevice);
            refreshAll();
        } catch (Exception ex) {
            logger.warn("{}: display not updated: {}", name, ex.getMessage());
        }
        // All values regularly, so the device can grey out what is not renewed (value_max_age_s)
        synchronized (pending) {
            ScheduledFuture<?> job = refreshJob;
            if (job != null) {
                job.cancel(false);
            }
            int interval = refreshInterval(info);
            refreshJob = scheduler.scheduleWithFixedDelay(this::refreshAll, interval, interval, TimeUnit.SECONDS);
        }
    }

    /** Seconds between two full value updates for a device with this Display.GetInfo */
    static int refreshInterval(JsonObject info) {
        JsonElement age = info.get("value_max_age_s");
        int maxAge = age != null && age.isJsonPrimitive() ? age.getAsInt() : VALUE_MAX_AGE_S;
        return Math.max(5, Math.min(REFRESH_SECONDS, maxAge / 3));
    }

    /** All values of the openHAB items of the layout (after a connect and regularly) */
    void refreshAll() {
        Rpc r = rpc;
        if (r == null || !display) {
            return;
        }
        List<String> all = new ArrayList<>();
        byItem.values().forEach(all::addAll);
        try {
            send(r, all);
        } catch (Exception e) {
            logger.debug("{}: values not sent ({}), sent again on reconnect", name, e.getMessage());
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
            ScheduledFuture<?> refresh = refreshJob;
            if (refresh != null) {
                refresh.cancel(false);
            }
            refreshJob = null;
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
        String itemName = widget != null ? source(widget, SOURCE_SYSTEM) : null;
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

    /** The layout on the device, for tests and logs */
    @Nullable
    JsonObject layout() {
        return layout;
    }
}
