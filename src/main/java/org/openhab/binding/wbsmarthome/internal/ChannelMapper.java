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
package org.openhab.binding.wbsmarthome.internal;

import static org.openhab.binding.wbsmarthome.internal.WbSmarthomeBindingConstants.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.wbsmarthome.internal.api.WbDtos;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.HSBType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.PercentType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StopMoveType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.types.UpDownType;
import org.openhab.core.types.Command;
import org.openhab.core.types.State;
import org.openhab.core.types.StateDescriptionFragment;
import org.openhab.core.types.StateDescriptionFragmentBuilder;
import org.openhab.core.types.StateOption;
import org.openhab.core.types.UnDefType;
import org.openhab.core.util.ColorUtil;
import org.openhab.core.thing.type.ChannelTypeUID;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/**
 * Maps the self description of a device (Device.GetEntities) to openHAB channels, and values in both directions.
 *
 * Channel ids: {@code <entity>} for the main state/command, {@code <entity>-<channel>} for channels
 * (entity ids are {@code [a-z0-9_]}, so the hyphen is unambiguous).
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public final class ChannelMapper {

    public enum Kind {
        SWITCH(CHANNEL_TYPE_SWITCH, "Switch"),
        SWITCH_RO(CHANNEL_TYPE_SWITCH_RO, "Switch"),
        NUMBER(CHANNEL_TYPE_NUMBER, "Number"),
        NUMBER_RO(CHANNEL_TYPE_NUMBER_RO, "Number"),
        STRING(CHANNEL_TYPE_STRING, "String"),
        STRING_RO(CHANNEL_TYPE_STRING_RO, "String"),
        BUTTON(CHANNEL_TYPE_BUTTON, "Switch"),
        ROLLERSHUTTER(CHANNEL_TYPE_ROLLERSHUTTER, "Rollershutter"),
        DIMMER(CHANNEL_TYPE_DIMMER, "Dimmer"),
        COLOR(CHANNEL_TYPE_COLOR, "Color"),
        TRIGGER(CHANNEL_TYPE_TRIGGER, "");

        public final ChannelTypeUID type;
        public final String itemType;

        Kind(ChannelTypeUID type, String itemType) {
            this.type = type;
            this.itemType = itemType;
        }
    }

    /** One openHAB channel of an entity */
    public record Spec(String channelId, String entityId, @Nullable String wbChannel, Kind kind, String label,
            @Nullable StateDescriptionFragment description, boolean advanced, @Nullable String pressValue,
            double brightnessScale) {
    }

    /** Where a command goes */
    public record Target(@Nullable String wbChannel, Object value) {
    }

    private static final Set<String> NUMERIC_STATE_CHANNELS = Set.of("current_temperature", "current_humidity",
            "temperature", "temperature_high", "temperature_low", "target_humidity", "percentage", "position",
            "tilt");

    private ChannelMapper() {
    }

    public static String channelId(String entityId, @Nullable String wbChannel) {
        return wbChannel == null ? entityId : entityId + "-" + wbChannel;
    }

    // ------------------------------------------------------------------
    // Entities -> channels
    // ------------------------------------------------------------------
    public static List<Spec> map(WbDtos.Entity e) {
        List<Spec> specs = new ArrayList<>();
        String name = e.name;
        String label = name != null ? name : humanize(e.id);
        boolean advanced = e.entity_category != null || Boolean.TRUE.equals(e.disabled_by_default);
        boolean coverWithPosition = "cover".equals(e.type) && e.channel("position") != null;

        Spec main = mainSpec(e, label, advanced);
        if (main != null) {
            specs.add(main);
        }
        List<WbDtos.Channel> channels = e.channels;
        if (channels != null) {
            for (WbDtos.Channel c : channels) {
                if (coverWithPosition && "position".equals(c.name) && main != null
                        && main.kind() == Kind.ROLLERSHUTTER) {
                    continue; // part of the rollershutter channel
                }
                specs.add(channelSpec(e, c, label + " " + humanize(c.name),
                        advanced || "attributes".equals(c.name)));
            }
        }
        return specs;
    }

    private static @Nullable Spec mainSpec(WbDtos.Entity e, String label, boolean advanced) {
        WbDtos.Command cmd = e.command;
        String id = e.id;
        switch (e.type) {
            case "trigger":
            case "event":
            case "tag":
                return new Spec(id, id, null, Kind.TRIGGER, label, null, advanced, null, 0);
            case "cover":
                if (cmd != null) {
                    return new Spec(id, id, null, Kind.ROLLERSHUTTER, label, null, advanced, null, 0);
                }
                break;
            case "light": {
                double scale = number(e.attr("brightness_scale"), 255);
                Kind kind = Kind.SWITCH;
                if (contains(e.attr("supported_color_modes"), "rgb", "hs", "xy", "rgbw", "rgbww")) {
                    kind = Kind.COLOR;
                } else if (Boolean.TRUE.equals(e.attr("brightness"))
                        || contains(e.attr("supported_color_modes"), "brightness", "color_temp")) {
                    kind = Kind.DIMMER;
                }
                return new Spec(id, id, null, kind, label, null, advanced, null, scale);
            }
            default:
                break;
        }
        List<String> cmdValues = cmd != null ? cmd.values : null;
        if (cmd != null && "list".equals(cmd.kind) && !e.state && cmdValues != null && cmdValues.size() == 1) {
            // button, scene: a switch that sends the single value
            return new Spec(id, id, null, Kind.BUTTON, label, null, advanced, cmdValues.get(0), 0);
        }
        if (cmd == null && !e.state) {
            return null;
        }
        Kind kind = kindFor(cmd, e.state, isNumericEntity(e), "binary_sensor".equals(e.type));
        return new Spec(id, id, null, kind, label, description(e, cmd, kind), advanced, null, 0);
    }

    private static Spec channelSpec(WbDtos.Entity e, WbDtos.Channel c, String label, boolean advanced) {
        boolean numeric = NUMERIC_STATE_CHANNELS.contains(c.name);
        Kind kind = kindFor(c.command, c.state, numeric, false);
        String id = channelId(e.id, c.name);
        StateDescriptionFragmentBuilder b = StateDescriptionFragmentBuilder.create().withReadOnly(c.command == null);
        addOptions(b, c.command);
        if (numeric && c.name.contains("temperature")) {
            Object unit = e.attr("temperature_unit");
            b.withPattern("F".equals(unit) ? "%.1f °F" : "%.1f °C");
            Object min = e.attr("min_temp");
            Object max = e.attr("max_temp");
            Object step = e.attr("temp_step");
            if (min instanceof Number n && c.command != null) {
                b.withMinimum(BigDecimal.valueOf(n.doubleValue()));
            }
            if (max instanceof Number n && c.command != null) {
                b.withMaximum(BigDecimal.valueOf(n.doubleValue()));
            }
            if (step instanceof Number n && c.command != null) {
                b.withStep(BigDecimal.valueOf(n.doubleValue()));
            }
        } else if (numeric && (c.name.contains("humidity") || c.name.equals("percentage")
                || c.name.equals("position") || c.name.equals("tilt"))) {
            b.withPattern("%d %%");
            if (c.command != null) {
                b.withMinimum(BigDecimal.ZERO).withMaximum(BigDecimal.valueOf(100)).withStep(BigDecimal.ONE);
            }
        }
        return new Spec(id, e.id, c.name, kind, label, b.build(), advanced, null, 0);
    }

    private static Kind kindFor(WbDtos.@Nullable Command cmd, boolean state, boolean numeric, boolean onoffState) {
        if (cmd == null) {
            if (onoffState) {
                return Kind.SWITCH_RO;
            }
            return numeric ? Kind.NUMBER_RO : Kind.STRING_RO;
        }
        return switch (cmd.kind) {
            case "onoff" -> Kind.SWITCH;
            case "number" -> Kind.NUMBER;
            default -> Kind.STRING;
        };
    }

    private static boolean isNumericEntity(WbDtos.Entity e) {
        return "number".equals(e.type) || ("sensor".equals(e.type) && (e.unit != null || e.state_class != null));
    }

    private static @Nullable StateDescriptionFragment description(WbDtos.Entity e, WbDtos.@Nullable Command cmd,
            Kind kind) {
        StateDescriptionFragmentBuilder b = StateDescriptionFragmentBuilder.create().withReadOnly(cmd == null);
        addOptions(b, cmd);
        List<String> entityOptions = e.options;
        if ("select".equals(e.type) && entityOptions != null && cmd == null) {
            b.withOptions(options(entityOptions));
        }
        if (kind == Kind.NUMBER || kind == Kind.NUMBER_RO) {
            Double min = e.min;
            Double max = e.max;
            Double step = e.step;
            if (min != null && max != null && "number".equals(e.type)) {
                b.withMinimum(BigDecimal.valueOf(min)).withMaximum(BigDecimal.valueOf(max));
            }
            if (step != null) {
                b.withStep(BigDecimal.valueOf(step));
            }
            String unit = e.unit;
            if (unit != null && !unit.isEmpty()) {
                b.withPattern("%s " + unit.replace("%", "%%"));
            }
        }
        return b.build();
    }

    private static void addOptions(StateDescriptionFragmentBuilder b, WbDtos.@Nullable Command cmd) {
        List<String> values = cmd != null ? cmd.values : null;
        if (cmd != null && "list".equals(cmd.kind) && values != null) {
            b.withOptions(options(values));
        }
    }

    private static List<StateOption> options(List<String> values) {
        List<StateOption> list = new ArrayList<>();
        for (String v : values) {
            list.add(new StateOption(v, humanize(v)));
        }
        return list;
    }

    // ------------------------------------------------------------------
    // Device value -> openHAB state
    // ------------------------------------------------------------------
    /**
     * @param wbChannel the channel the value belongs to (may differ from the spec: the position of a cover feeds
     *            the rollershutter)
     * @return the state or null if the value does not change the channel
     */
    public static @Nullable State toState(Spec spec, @Nullable String wbChannel, String value) {
        switch (spec.kind()) {
            case SWITCH:
            case SWITCH_RO:
                return "ON".equals(value) ? OnOffType.ON : "OFF".equals(value) ? OnOffType.OFF : UnDefType.UNDEF;
            case NUMBER:
            case NUMBER_RO:
                try {
                    return new DecimalType(new BigDecimal(value.trim()));
                } catch (NumberFormatException e) {
                    return UnDefType.UNDEF;
                }
            case STRING:
            case STRING_RO:
                return new StringType(value);
            case ROLLERSHUTTER:
                if ("position".equals(wbChannel)) {
                    try {
                        // device: 100 = open, openHAB: 0 = up/open
                        int open = new BigDecimal(value.trim()).setScale(0, RoundingMode.HALF_UP).intValue();
                        return new PercentType(Math.max(0, Math.min(100, 100 - open)));
                    } catch (NumberFormatException e) {
                        return UnDefType.UNDEF;
                    }
                }
                return switch (value.toLowerCase(Locale.ROOT)) {
                    case "open" -> PercentType.ZERO;
                    case "closed" -> PercentType.HUNDRED;
                    default -> null; // opening, closing, stopped: wait for the position
                };
            case DIMMER:
            case COLOR:
                return lightState(spec, value);
            case BUTTON:
            case TRIGGER:
            default:
                return null;
        }
    }

    private static @Nullable State lightState(Spec spec, String value) {
        JsonObject json = parseObject(value);
        if (json == null) {
            return UnDefType.UNDEF;
        }
        boolean on = json.has("state") && "ON".equals(json.get("state").getAsString());
        int brightness = 100;
        JsonElement br = json.get("brightness");
        if (br != null && br.isJsonPrimitive() && br.getAsJsonPrimitive().isNumber()) {
            brightness = (int) Math.round(br.getAsDouble() / spec.brightnessScale() * 100);
            brightness = Math.max(0, Math.min(100, brightness));
        }
        if (spec.kind() == Kind.DIMMER) {
            return new PercentType(on ? brightness : 0);
        }
        JsonElement color = json.get("color");
        HSBType hsb = HSBType.WHITE;
        if (color != null && color.isJsonObject()) {
            JsonObject c = color.getAsJsonObject();
            if (c.has("r") && c.has("g") && c.has("b")) {
                hsb = HSBType.fromRGB(c.get("r").getAsInt(), c.get("g").getAsInt(), c.get("b").getAsInt());
            }
        }
        return new HSBType(hsb.getHue(), hsb.getSaturation(), new PercentType(on ? brightness : 0));
    }

    // ------------------------------------------------------------------
    // openHAB command -> device value
    // ------------------------------------------------------------------
    public static @Nullable Target toCommand(Spec spec, Command command) {
        switch (spec.kind()) {
            case SWITCH:
                if (command instanceof OnOffType onOff) {
                    return new Target(spec.wbChannel(), onOff == OnOffType.ON ? "ON" : "OFF");
                }
                return null;
            case BUTTON: {
                String press = spec.pressValue();
                return command == OnOffType.ON && press != null ? new Target(null, press) : null;
            }
            case NUMBER:
                if (command instanceof QuantityType<?> q) {
                    return new Target(spec.wbChannel(), q.toBigDecimal());
                }
                if (command instanceof DecimalType d) {
                    return new Target(spec.wbChannel(), d.toBigDecimal());
                }
                return null;
            case STRING:
                return command instanceof StringType s ? new Target(spec.wbChannel(), s.toFullString()) : null;
            case ROLLERSHUTTER:
                if (command == UpDownType.UP) {
                    return new Target(null, "OPEN");
                }
                if (command == UpDownType.DOWN) {
                    return new Target(null, "CLOSE");
                }
                if (command == StopMoveType.STOP) {
                    return new Target(null, "STOP");
                }
                if (command instanceof PercentType p) {
                    return new Target("position", 100 - p.intValue());
                }
                return null;
            case DIMMER:
            case COLOR:
                return lightCommand(spec, command);
            default:
                return null;
        }
    }

    private static @Nullable Target lightCommand(Spec spec, Command command) {
        JsonObject json = new JsonObject();
        if (command instanceof HSBType hsb) {
            int[] rgb = rgb(hsb);
            JsonObject color = new JsonObject();
            color.addProperty("r", rgb[0]);
            color.addProperty("g", rgb[1]);
            color.addProperty("b", rgb[2]);
            boolean on = hsb.getBrightness().intValue() > 0;
            json.addProperty("state", on ? "ON" : "OFF");
            if (on) {
                json.add("color", color);
                json.addProperty("brightness", scaled(spec, hsb.getBrightness()));
            }
        } else if (command instanceof PercentType p) {
            json.addProperty("state", p.intValue() > 0 ? "ON" : "OFF");
            if (p.intValue() > 0) {
                json.addProperty("brightness", scaled(spec, p));
            }
        } else if (command instanceof OnOffType onOff) {
            json.addProperty("state", onOff == OnOffType.ON ? "ON" : "OFF");
        } else {
            return null;
        }
        return new Target(null, json);
    }

    /** RGB of hue and saturation at full brightness; the brightness is sent separately */
    private static int[] rgb(HSBType hsb) {
        return ColorUtil.hsbToRgb(new HSBType(hsb.getHue(), hsb.getSaturation(), PercentType.HUNDRED));
    }

    private static long scaled(Spec spec, PercentType p) {
        return Math.round(p.doubleValue() / 100.0 * spec.brightnessScale());
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------
    static String humanize(String id) {
        String s = id.replace('_', ' ').trim();
        return s.isEmpty() ? id : Character.toUpperCase(s.charAt(0)) + s.substring(1).toLowerCase(Locale.ROOT);
    }

    private static boolean contains(@Nullable Object list, String... values) {
        if (list instanceof List<?> l) {
            for (String v : values) {
                if (l.contains(v)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static double number(@Nullable Object value, double fallback) {
        return value instanceof Number n && n.doubleValue() > 0 ? n.doubleValue() : fallback;
    }

    private static @Nullable JsonObject parseObject(String value) {
        try {
            JsonElement json = JsonParser.parseString(value);
            return json.isJsonObject() ? json.getAsJsonObject() : null;
        } catch (JsonParseException e) {
            return null;
        }
    }
}
