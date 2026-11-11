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
package org.openhab.binding.wbsmarthome.internal.api;

import java.util.List;
import java.util.Map;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

/**
 * Data of the WB Smarthome local API, protocol version 1 (deserialized with Gson).
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public final class WbDtos {

    private WbDtos() {
    }

    /** Device.GetInfo / GET /info */
    public static class DeviceInfo {
        public String id = "";
        public String name = "";
        public String model = "";
        public String serial = "";
        public @Nullable String manufacturer;
        public @Nullable String sw_version;
        public @Nullable String hw_version;
        public @Nullable String configuration_url;
        public String mac = "";
        public int api;
        public @Nullable Boolean auth;
        /** wake-up period of a sleeping device in seconds, 0: always on */
        public int sleep;
        public @Nullable String entities_hash;
    }

    /** Accepted values of a command */
    public static class Command {
        public String kind = "any";
        public @Nullable List<String> values;
    }

    public static class Channel {
        public String name = "";
        public boolean state;
        public @Nullable Command command;
    }

    /** One entry of Device.GetEntities */
    public static class Entity {
        public String id = "";
        public String type = "";
        public @Nullable String name;
        public @Nullable String device_class;
        public @Nullable String unit;
        public @Nullable String state_class;
        public @Nullable String entity_category;
        public @Nullable String icon;
        public @Nullable Boolean disabled_by_default;
        public @Nullable Double min;
        public @Nullable Double max;
        public @Nullable Double step;
        public @Nullable List<String> options;
        public @Nullable String trigger_type;
        public @Nullable String trigger_subtype;
        public boolean state;
        public @Nullable Command command;
        public @Nullable List<Channel> channels;
        public @Nullable Map<String, Object> attrs;

        public @Nullable Channel channel(String channelName) {
            List<Channel> list = channels;
            if (list != null) {
                for (Channel c : list) {
                    if (c.name.equals(channelName)) {
                        return c;
                    }
                }
            }
            return null;
        }

        public @Nullable Object attr(String key) {
            Map<String, Object> map = attrs;
            return map != null ? map.get(key) : null;
        }
    }

    public static class EntitiesResult {
        public @Nullable List<Entity> entities;
    }

    public static class StateEntry {
        public String id = "";
        public @Nullable String channel;
        public @Nullable String value;
    }

    public static class StatesResult {
        public @Nullable List<StateEntry> states;
    }
}
