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

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.openhab.core.thing.ThingTypeUID;
import org.openhab.core.thing.type.ChannelTypeUID;

/**
 * Constants of the WB Smarthome binding.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public class WbSmarthomeBindingConstants {

    public static final String BINDING_ID = "wbsmarthome";

    public static final ThingTypeUID THING_TYPE_DEVICE = new ThingTypeUID(BINDING_ID, "device");

    /** mDNS service of the local API */
    public static final String SERVICE_TYPE = "_wb-smarthome._tcp.local.";

    /** Protocol version supported by this binding */
    public static final int API_VERSION = 1;

    // Configuration and properties
    public static final String CONFIG_HOST = "host";
    public static final String CONFIG_PORT = "port";
    public static final String CONFIG_TOKEN = "token";
    public static final String PROPERTY_ID = "id";
    public static final String PROPERTY_MAC = "macAddress";
    public static final String PROPERTY_API = "apiVersion";
    public static final String PROPERTY_SLEEP = "sleepPeriod";
    public static final String PROPERTY_ENTITIES_HASH = "entitiesHash";
    public static final String CONFIG_HUB_TOKEN = "hubToken";
    public static final String CONFIG_FIRMWARE_URL = "firmwareUrl";
    public static final String CONFIG_FIRMWARE_HEADER = "firmwareHeader";

    /** Sleeping devices stay ONLINE until 1.5 x period + 30 s after their last wake-up (protocol 13.1) */
    public static final double SLEEP_GRACE_FACTOR = 1.5;
    public static final int SLEEP_GRACE_SECONDS = 30;

    // Generic channel types, specialised per channel with dynamic state descriptions
    public static final ChannelTypeUID CHANNEL_TYPE_SWITCH = new ChannelTypeUID(BINDING_ID, "switch");
    public static final ChannelTypeUID CHANNEL_TYPE_SWITCH_RO = new ChannelTypeUID(BINDING_ID, "switch-ro");
    public static final ChannelTypeUID CHANNEL_TYPE_NUMBER = new ChannelTypeUID(BINDING_ID, "number");
    public static final ChannelTypeUID CHANNEL_TYPE_NUMBER_RO = new ChannelTypeUID(BINDING_ID, "number-ro");
    public static final ChannelTypeUID CHANNEL_TYPE_STRING = new ChannelTypeUID(BINDING_ID, "string");
    public static final ChannelTypeUID CHANNEL_TYPE_STRING_RO = new ChannelTypeUID(BINDING_ID, "string-ro");
    public static final ChannelTypeUID CHANNEL_TYPE_BUTTON = new ChannelTypeUID(BINDING_ID, "button");
    public static final ChannelTypeUID CHANNEL_TYPE_ROLLERSHUTTER = new ChannelTypeUID(BINDING_ID, "rollershutter");
    public static final ChannelTypeUID CHANNEL_TYPE_DIMMER = new ChannelTypeUID(BINDING_ID, "dimmer");
    public static final ChannelTypeUID CHANNEL_TYPE_COLOR = new ChannelTypeUID(BINDING_ID, "color");
    public static final ChannelTypeUID CHANNEL_TYPE_TRIGGER = new ChannelTypeUID(BINDING_ID, "trigger");
}
