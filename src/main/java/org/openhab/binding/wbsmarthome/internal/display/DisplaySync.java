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
import org.openhab.core.library.types.NextPreviousType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.OpenClosedType;
import org.openhab.core.library.types.PercentType;
import org.openhab.core.library.types.PlayPauseType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StopMoveType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.types.UpDownType;
import org.openhab.core.types.Command;
import org.openhab.core.types.State;
import org.openhab.core.types.StateDescription;
import org.openhab.core.types.StateOption;
import org.openhab.core.types.UnDefType;
import org.openhab.core.util.ColorUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/**
 * Displays (Tegulo): layout, values and controls between openHAB and the device.
 *
 * <p>
 * The device stores the layout, including the data source of every widget per smart home system: one item for the
 * whole widget ({@code "source": {"openhab": "Desk_Light"}}) or one item per field of the widget type
 * ({@code {"openhab": {"current": "Office_Temp", "target": "Office_Setpoint"}}}, see {@link #FIELDS}). The binding
 * reads the layout on every connect (Display.GetLayout). The device asks for values (notification Display.Request):
 * the binding answers with the states of the openHAB items of the requested widgets and sends the changes of the
 * {@code watch} widgets until the next request. Taps and controls arrive as Display.Action and become a command to
 * the item of the widget; nothing else can be triggered from the device.
 *
 * <p>
 * The thing parameter {@code displayLayout} is only a way to edit the layout (with {@code "item"} or
 * {@code "items": {field: item}} as short forms of the openHAB source): it is written to the device when it changed
 * since it was last written, keeping the sources of other systems. Afterwards the device stays the place of the
 * configuration, also when another system changes it.
 *
 * <p>
 * Without OSGi: the handler passes the RPC call, the item lookup, the command publisher and the storage of the last
 * written version in, so it can be tested on its own.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public class DisplaySync {

    public static final String SOURCE_SYSTEM = "openhab";
    public static final String NOTIFY_REQUEST = "Display.Request";
    public static final String NOTIFY_ACTION = "Display.Action";
    static final String NO_VALUE = "–";
    static final int MAX_STATE_BYTES = 63;
    static final int MAX_UNIT_BYTES = 11;
    static final int MAX_ATTR_BYTES = 47;
    private static final long DEBOUNCE_MS = 300;

    /** The widget catalog of the firmware: fields (the first one is the state, the others attrs) */
    static final Map<String, List<String>> FIELDS = Map.ofEntries(Map.entry("clock", List.of()),
            Map.entry("tile", List.of("state")), Map.entry("sensor", List.of("state")),
            Map.entry("text", List.of("state")), Map.entry("button", List.of()),
            Map.entry("light", List.of("state", "brightness", "color")), Map.entry("switch", List.of("state")),
            Map.entry("thermostat", List.of("current", "target", "mode", "action", "min", "max", "step", "modes")),
            Map.entry("climate", List.of("temperature", "humidity", "co2")),
            Map.entry("cover", List.of("state", "position")),
            Map.entry("weather", List.of("condition", "temperature", "humidity", "wind", "day1", "day2", "day3")),
            Map.entry("energy", List.of("power", "today")),
            Map.entry("media", List.of("state", "title", "artist", "volume")),
            Map.entry("car", List.of("battery", "range", "charging", "plugged", "location")));
    /** Controls of the predefined widgets */
    static final Map<String, List<String>> CONTROLS = Map.of("light", List.of("toggle", "set", "color"), "switch",
            List.of("toggle"), "thermostat", List.of("set", "mode"), "cover", List.of("up", "stop", "down", "set"),
            "media", List.of("previous", "play_pause", "next", "set"));
    /** Icons for item categories (the device shows the Material Design Icons of its font) */
    static final Map<String, String> CATEGORY_ICONS = Map.ofEntries(Map.entry("light", "mdi:lightbulb"),
            Map.entry("lightbulb", "mdi:lightbulb"), Map.entry("slider", "mdi:lightbulb"),
            Map.entry("temperature", "mdi:thermometer"), Map.entry("humidity", "mdi:water-percent"),
            Map.entry("energy", "mdi:lightning-bolt"), Map.entry("energy_power", "mdi:flash"),
            Map.entry("solarplant", "mdi:solar-power"), Map.entry("blinds", "mdi:blinds"),
            Map.entry("rollershutter", "mdi:window-shutter"), Map.entry("door", "mdi:door"),
            Map.entry("frontdoor", "mdi:door"), Map.entry("window", "mdi:window-open"),
            Map.entry("garagedoor", "mdi:garage"), Map.entry("switch", "mdi:toggle-switch"),
            Map.entry("poweroutlet", "mdi:power-socket-de"), Map.entry("heating", "mdi:radiator"),
            Map.entry("radiator", "mdi:radiator"), Map.entry("climate", "mdi:thermostat"), Map.entry("fan", "mdi:fan"),
            Map.entry("music", "mdi:music"), Map.entry("mediacontrol", "mdi:music"),
            Map.entry("soundvolume", "mdi:speaker"), Map.entry("television", "mdi:television"),
            Map.entry("car", "mdi:car"), Map.entry("battery", "mdi:battery"), Map.entry("lock", "mdi:lock"),
            Map.entry("motion", "mdi:motion-sensor"), Map.entry("smoke", "mdi:smoke-detector"),
            Map.entry("water", "mdi:water"), Map.entry("sun", "mdi:weather-sunny"), Map.entry("garden", "mdi:flower"),
            Map.entry("washingmachine", "mdi:washing-machine"), Map.entry("cistern", "mdi:water-boiler"),
            Map.entry("camera", "mdi:cctv"), Map.entry("alarm", "mdi:alarm-light"),
            Map.entry("time", "mdi:clock-outline"));
    private static final Set<String> LEGACY_TYPES = Set.of("tile", "sensor", "text", "button");
    private static final Set<String> NUMBER_FIELDS = Set.of("brightness", "current", "target", "temperature",
            "humidity", "co2", "position", "volume", "battery", "power");
    private static final Set<String> BOOL_FIELDS = Set.of("charging", "plugged");
    private static final Set<String> UNIT_TEXT_FIELDS = Set.of("range", "today", "wind");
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
    /** item name -> ids of the watched widgets that show it (Display.Request "watch") */
    private volatile Map<String, List<String>> byItem = Map.of();

    private final Set<String> pending = new LinkedHashSet<>();
    private @Nullable ScheduledFuture<?> flushJob;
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

    /** Items whose changes matter (for the event subscriber): those of the watched widgets */
    public Set<String> items() {
        return byItem.keySet();
    }

    private void index(@Nullable JsonObject current) {
        Map<String, JsonObject> w = new LinkedHashMap<>();
        if (current != null) {
            for (JsonObject widget : widgets(current)) {
                String id = string(widget, "id");
                Refs refs = refs(widget);
                if (id != null && (refs.main() != null || !refs.fields().isEmpty())) {
                    w.put(id, widget);
                }
            }
        }
        layout = current;
        widgets = w;
    }

    /** Buttons only start their item, clocks have none */
    private boolean showsValue(String widgetId) {
        JsonObject widget = widgets.get(widgetId);
        String type = widget != null ? string(widget, "type") : null;
        return widget != null && !"clock".equals(type) && !"button".equals(type) && !widget.has("text");
    }

    /** Follow the items of these widgets until the next request */
    private void watch(List<String> widgetIds) {
        Map<String, List<String>> b = new HashMap<>();
        for (String id : widgetIds) {
            JsonObject widget = widgets.get(id);
            if (widget == null || !showsValue(id)) {
                continue;
            }
            Refs refs = refs(widget);
            Set<String> names = new LinkedHashSet<>(refs.fields().values());
            String main = refs.main();
            if (main != null) {
                names.add(main);
            }
            names.forEach(name -> b.computeIfAbsent(name, k -> new ArrayList<>()).add(id));
        }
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

    /**
     * {@code "item"} (one item) or {@code "items"} (one per field) of a widget, the short forms of the parameter,
     * become its openHAB source.
     */
    static JsonObject normalize(JsonObject config) {
        JsonObject result = config.deepCopy();
        for (JsonObject widget : widgets(result)) {
            JsonElement item = widget.remove("item");
            JsonElement perField = widget.remove("items");
            if (perField != null && perField.isJsonObject()) {
                item = perField;
            }
            if (item != null && (item.isJsonPrimitive() || item.isJsonObject())) {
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
        JsonElement ref = sourceElement(widget, system);
        return ref != null && ref.isJsonPrimitive() ? ref.getAsString() : null;
    }

    private static @Nullable JsonElement sourceElement(JsonObject widget, String system) {
        JsonElement source = widget.get("source");
        return source != null && source.isJsonObject() ? source.getAsJsonObject().get(system) : null;
    }

    /** Item for the whole widget and items per field */
    record Refs(@Nullable String main, Map<String, String> fields) {
    }

    static Refs refs(JsonObject widget) {
        JsonElement ref = sourceElement(widget, SOURCE_SYSTEM);
        if (ref != null && ref.isJsonPrimitive()) {
            return new Refs(ref.getAsString(), Map.of());
        }
        Map<String, String> fields = new LinkedHashMap<>();
        if (ref != null && ref.isJsonObject()) {
            ref.getAsJsonObject().entrySet().forEach(e -> {
                if (e.getValue().isJsonPrimitive()) {
                    fields.put(e.getKey(), e.getValue().getAsString());
                }
            });
        }
        return new Refs(null, fields);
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
            JsonElement mine = sourceElement(widget, SOURCE_SYSTEM);
            if (mine != null) {
                sources.add(SOURCE_SYSTEM, mine.deepCopy());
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

    JsonObject value(String widgetId) {
        JsonObject widget = widgets.getOrDefault(widgetId, new JsonObject());
        String type = string(widget, "type");
        Refs refs = refs(widget);
        JsonObject value = new JsonObject();
        value.addProperty("widget", widgetId);
        if (type == null || LEGACY_TYPES.contains(type)) {
            String main = refs.main();
            Item item = main != null ? items.apply(main) : null;
            String[] text = format(item != null ? item.getState() : UnDefType.UNDEF);
            value.addProperty("state", clip(text[0], MAX_STATE_BYTES));
            value.addProperty("unit", clip(text[1], MAX_UNIT_BYTES));
            String icon = icon(item);
            if (icon != null) {
                value.addProperty("icon", icon);
            }
            return value;
        }
        List<String> fields = FIELDS.getOrDefault(type, List.of());
        String first = fields.isEmpty() ? "state" : fields.get(0);
        Map<String, JsonElement> values = new LinkedHashMap<>();
        @Nullable
        String unit = null;
        String main = refs.main();
        if (main != null) {
            State state = stateOf(main);
            values.put(first, fieldValue(type, first, state));
            unit = unitOf(state);
            if ("light".equals(type)) {
                values.put("brightness", fieldValue(type, "brightness", state));
                if (state instanceof HSBType) {
                    values.put("color", fieldValue(type, "color", state));
                }
            } else if ("cover".equals(type)) {
                values.put("position", fieldValue(type, "position", state));
            }
        }
        for (Map.Entry<String, String> e : refs.fields().entrySet()) {
            if (!fields.contains(e.getKey())) {
                continue;
            }
            State state = stateOf(e.getValue());
            values.put(e.getKey(), fieldValue(type, e.getKey(), state));
            if (first.equals(e.getKey())) {
                unit = unitOf(state);
            }
            Item item = items.apply(e.getValue());
            if ("thermostat".equals(type) && item != null) {
                limits(item, e.getKey(), values);
            }
        }
        String mainItem = main != null ? main : refs.fields().get(first);
        String icon = icon(mainItem != null ? items.apply(mainItem) : null);
        if (icon != null) {
            value.addProperty("icon", icon);
        }
        JsonObject attrs = new JsonObject();
        values.forEach((field, v) -> {
            if (first.equals(field)) {
                value.addProperty("state", v.isJsonNull() ? NO_VALUE : clip(v.getAsString(), MAX_STATE_BYTES));
            } else {
                attrs.add(field, v);
            }
        });
        if (unit != null && !unit.isEmpty() && !"%".equals(unit)) {
            value.addProperty("unit", clip(unit, MAX_UNIT_BYTES));
        }
        if (attrs.size() > 0) {
            value.add("attrs", attrs);
        }
        return value;
    }

    /** Limits of a setpoint (state description) and the modes of a mode item (its options) */
    private static void limits(Item item, String field, Map<String, JsonElement> values) {
        StateDescription description = item.getStateDescription();
        if (description == null) {
            return;
        }
        if ("target".equals(field)) {
            BigDecimal min = description.getMinimum();
            BigDecimal max = description.getMaximum();
            BigDecimal step = description.getStep();
            if (min != null) {
                values.putIfAbsent("min", num(min));
            }
            if (max != null) {
                values.putIfAbsent("max", num(max));
            }
            if (step != null) {
                values.putIfAbsent("step", num(step));
            }
        } else if ("mode".equals(field) && !description.getOptions().isEmpty()) {
            String modes = String.join(",", description.getOptions().stream().map(StateOption::getValue).toList());
            values.putIfAbsent("modes", new com.google.gson.JsonPrimitive(clip(modes, MAX_ATTR_BYTES)));
        }
    }

    /** mdi icon for the category of an item, or null */
    static @Nullable String icon(@Nullable Item item) {
        String category = item != null ? item.getCategory() : null;
        if (category == null) {
            return null;
        }
        String c = category.toLowerCase(java.util.Locale.ROOT);
        return c.startsWith("mdi:") ? c : CATEGORY_ICONS.get(c.replaceFirst("^oh:(classic:)?", ""));
    }

    private State stateOf(String itemName) {
        Item item = items.apply(itemName);
        return item != null ? item.getState() : UnDefType.UNDEF;
    }

    private static @Nullable String unitOf(State state) {
        return state instanceof QuantityType<?> q ? q.getUnit().toString() : null;
    }

    private static @Nullable BigDecimal number(State state) {
        if (state instanceof QuantityType<?> q) {
            return q.toBigDecimal();
        }
        if (state instanceof DecimalType d) {
            return d.toBigDecimal();
        }
        return null;
    }

    private static JsonElement num(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return new com.google.gson.JsonPrimitive(stripped.scale() < 0 ? stripped.setScale(0) : stripped);
    }

    /** The value of one field of a widget from an item state */
    static JsonElement fieldValue(String type, String field, State state) {
        if (state instanceof UnDefType) {
            return JsonNull.INSTANCE;
        }
        PercentType percent = state.as(PercentType.class);
        if ("state".equals(field)) {
            if ("cover".equals(type)) {
                OpenClosedType contact = state.as(OpenClosedType.class);
                if (percent != null && !(state instanceof OpenClosedType)) {
                    return new com.google.gson.JsonPrimitive(percent.intValue() >= 100 ? "closed" : "open");
                }
                return new com.google.gson.JsonPrimitive(contact == OpenClosedType.CLOSED ? "closed" : "open");
            }
            if ("media".equals(type) && state instanceof PlayPauseType play) {
                return new com.google.gson.JsonPrimitive(play == PlayPauseType.PLAY ? "playing" : "paused");
            }
            OnOffType onOff = state.as(OnOffType.class);
            if (("light".equals(type) || "switch".equals(type)) && onOff != null) {
                return new com.google.gson.JsonPrimitive(onOff == OnOffType.ON ? "on" : "off");
            }
        }
        if ("position".equals(field)) {
            if (state instanceof PercentType shutter) { // Rollershutter: 0 is open, the widget shows 100 as open
                return num(BigDecimal.valueOf(100).subtract(shutter.toBigDecimal()));
            }
            BigDecimal n = number(state);
            return n != null ? num(n) : JsonNull.INSTANCE;
        }
        if ("color".equals(field)) {
            HSBType hsb = state instanceof HSBType h ? h : null;
            if (hsb == null) {
                return JsonNull.INSTANCE;
            }
            int[] rgb = ColorUtil.hsbToRgb(new HSBType(hsb.getHue(), hsb.getSaturation(), PercentType.HUNDRED));
            return new com.google.gson.JsonPrimitive(String.format("#%02x%02x%02x", rgb[0], rgb[1], rgb[2]));
        }
        if ("brightness".equals(field)) {
            OnOffType onOff = state.as(OnOffType.class);
            return percent != null && onOff == OnOffType.ON ? num(percent.toBigDecimal()) : JsonNull.INSTANCE;
        }
        if (BOOL_FIELDS.contains(field)) {
            OnOffType onOff = state.as(OnOffType.class);
            return new com.google.gson.JsonPrimitive(onOff == OnOffType.ON || state == OpenClosedType.OPEN);
        }
        if (NUMBER_FIELDS.contains(field)) {
            BigDecimal n = number(state);
            if (n != null) {
                return num(n);
            }
        }
        String[] text = format(state);
        String result = UNIT_TEXT_FIELDS.contains(field) && !text[1].isEmpty() ? text[0] + " " + text[1] : text[0];
        if (state instanceof StringType) {
            result = state.toString();
        }
        boolean first = FIELDS.getOrDefault(type, List.of()).indexOf(field) == 0;
        return new com.google.gson.JsonPrimitive(clip(result, first ? MAX_STATE_BYTES : MAX_ATTR_BYTES));
    }

    // ------------------------------------------------------------------
    // Synchronisation
    // ------------------------------------------------------------------
    /**
     * After every (re)connect or wake-up: read the layout from the device and write the parameter if it changed since
     * it was last written. The device asks for the values then (Display.Request). Blocks: call it from the scheduler.
     */
    public synchronized void connected(Rpc rpc) {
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
            JsonObject onDevice = readLayout(rpc);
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
            if (!info.has("request_interval_s")) {
                // Firmware without Display.Request: send everything and follow it
                List<String> all = new ArrayList<>(widgets.keySet());
                answer(rpc, all, all);
            }
        } catch (Exception ex) {
            logger.warn("{}: display not updated: {}", name, ex.getMessage());
        }
    }

    private static @Nullable JsonObject readLayout(Rpc rpc) throws Exception {
        JsonElement result = rpc.call("Display.GetLayout", null);
        JsonElement current = result.isJsonObject() ? result.getAsJsonObject().get("layout") : null;
        return current != null && current.isJsonObject() && current.getAsJsonObject().has("pages")
                ? current.getAsJsonObject()
                : null;
    }

    private static boolean isMethodNotFound(Exception e) {
        return e instanceof org.openhab.binding.wbsmarthome.internal.api.WbSmarthomeClient.RpcException rpc
                && rpc.code == -32601;
    }

    /** Notification of the device (connection thread: the work is done by the scheduler) */
    public void onNotification(String method, JsonObject params) {
        if (NOTIFY_REQUEST.equals(method)) {
            scheduler.execute(() -> handleRequest(params));
        } else if (NOTIFY_ACTION.equals(method)) {
            onAction(params);
        }
    }

    /** Display.Request: values of the requested widgets, follow the watched ones */
    synchronized void handleRequest(JsonObject params) {
        Rpc r = rpc;
        if (r == null || !display) {
            return;
        }
        try {
            JsonObject current = layout;
            JsonElement version = params.get("layout_version");
            JsonElement known = current != null ? current.get("version") : null;
            if (current == null || version == null || known == null || version.getAsLong() != known.getAsLong()) {
                index(readLayout(r)); // changed by another system (Home Assistant) or not read yet
            }
            answer(r, strings(params.get("widgets")), strings(params.get("watch")));
        } catch (Exception e) {
            logger.debug("{}: request not answered: {}", name, e.getMessage());
        }
    }

    private void answer(Rpc r, List<String> requested, List<String> watched) throws Exception {
        watch(watched);
        send(r, requested.stream().filter(this::showsValue).toList());
    }

    private static List<String> strings(@Nullable JsonElement array) {
        List<String> result = new ArrayList<>();
        if (array != null && array.isJsonArray()) {
            array.getAsJsonArray().forEach(e -> {
                if (e.isJsonPrimitive()) {
                    result.add(e.getAsString());
                }
            });
        }
        return result;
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

    /** An item changed (event subscriber): its watched widgets are sent after a short pause, together. */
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
            logger.debug("{}: values not sent ({}), sent again on the next request", name, e.getMessage());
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
        byItem = Map.of();
        rpc = null;
    }

    // ------------------------------------------------------------------
    // Taps and controls (Display.Action)
    // ------------------------------------------------------------------
    /** Display.Action of the device. @return true if a command was sent */
    public boolean onAction(JsonObject params) {
        String widgetId = string(params, "widget");
        String action = string(params, "action");
        JsonObject widget = widgetId != null ? widgets.get(widgetId) : null;
        if (widget == null || action == null) {
            logger.debug("{}: ignoring {} on widget {}", name, action, widgetId);
            return false;
        }
        String type = string(widget, "type");
        List<String> allowed = CONTROLS.get(type);
        if (allowed == null) {
            String layoutAction = string(widget, "action");
            allowed = layoutAction != null ? List.of(layoutAction) : List.of();
        }
        if (!allowed.contains(action) || "page".equals(action)) {
            logger.debug("{}: widget {} has no {}", name, widgetId, action);
            return false;
        }
        Refs refs = refs(widget);
        Map<String, String> fields = refs.fields();
        @Nullable
        String fieldItem = switch (action) {
            case "set" -> fields.get(switch (type != null ? type : "") {
                case "light" -> "brightness";
                case "cover" -> "position";
                case "media" -> "volume";
                default -> "target";
            });
            case "up", "down", "stop" -> fields.containsKey("position") ? fields.get("position") : fields.get("state");
            case "mode" -> fields.get("mode");
            case "color" -> fields.get("color");
            default -> fields.get("state");
        };
        String main = refs.main();
        String itemName = fieldItem != null ? fieldItem : main;
        Item item = itemName != null ? items.apply(itemName) : null;
        if (itemName == null || item == null) {
            logger.debug("{}: no item for {} on widget {}", name, action, widgetId);
            return false;
        }
        JsonElement v = params.get("value");
        BigDecimal value = v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber() ? v.getAsBigDecimal()
                : null;
        if ("cover".equals(type) && value != null && item.getState() instanceof PercentType
                && item.getAcceptedCommandTypes().contains(UpDownType.class)) {
            value = BigDecimal.valueOf(100).subtract(value); // Rollershutter: 0 % is open, the widget: 100
        }
        Command command = command(item, action, value, string(params, "option"));
        if (command == null) {
            logger.debug("{}: item {} does not accept {}", name, itemName, action);
            return false;
        }
        sendCommand.accept(itemName, command);
        return true;
    }

    /** The command for a tap without a value (toggle, press) */
    static @Nullable Command command(Item item, String action) {
        return command(item, action, null, null);
    }

    static @Nullable Command command(Item item, String action, @Nullable BigDecimal value) {
        return command(item, action, value, null);
    }

    /** The command for an action of a widget: toggle switches the state, press sends ON, set the value, ... */
    static @Nullable Command command(Item item, String action, @Nullable BigDecimal value, @Nullable String option) {
        List<Class<? extends Command>> accepted = item.getAcceptedCommandTypes();
        State state = item.getState();
        switch (action) {
            case "toggle" -> {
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
            case "press" -> {
                return accepted.contains(OnOffType.class) ? OnOffType.ON : null;
            }
            case "set" -> {
                if (value == null) {
                    return null;
                }
                if (accepted.contains(PercentType.class)) {
                    return new PercentType(value.max(BigDecimal.ZERO).min(BigDecimal.valueOf(100)).setScale(0,
                            java.math.RoundingMode.HALF_UP));
                }
                if (state instanceof QuantityType<?> q && accepted.contains(QuantityType.class)) {
                    return new QuantityType<>(value.toPlainString() + " " + q.getUnit());
                }
                return accepted.contains(DecimalType.class) ? new DecimalType(value) : null;
            }
            case "up", "down" -> {
                return accepted.contains(UpDownType.class) ? ("up".equals(action) ? UpDownType.UP : UpDownType.DOWN)
                        : null;
            }
            case "stop" -> {
                return accepted.contains(StopMoveType.class) ? StopMoveType.STOP : null;
            }
            case "play_pause" -> {
                return accepted.contains(PlayPauseType.class)
                        ? (state == PlayPauseType.PLAY ? PlayPauseType.PAUSE : PlayPauseType.PLAY)
                        : null;
            }
            case "mode" -> {
                return option != null && !option.isEmpty() && accepted.contains(StringType.class)
                        ? new StringType(option)
                        : null;
            }
            case "color" -> {
                if (option == null || !option.matches("#[0-9a-fA-F]{6}") || !accepted.contains(HSBType.class)) {
                    return null;
                }
                int rgb = Integer.parseInt(option.substring(1), 16);
                return ColorUtil.rgbToHsb(new int[] { rgb >> 16 & 0xFF, rgb >> 8 & 0xFF, rgb & 0xFF });
            }
            case "next", "previous" -> {
                return accepted.contains(NextPreviousType.class)
                        ? ("next".equals(action) ? NextPreviousType.NEXT : NextPreviousType.PREVIOUS)
                        : null;
            }
            default -> {
                return null;
            }
        }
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
