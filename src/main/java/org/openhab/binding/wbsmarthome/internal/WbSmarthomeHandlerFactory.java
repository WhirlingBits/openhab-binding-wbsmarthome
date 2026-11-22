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

import static org.openhab.binding.wbsmarthome.internal.WbSmarthomeBindingConstants.THING_TYPE_DEVICE;

import java.util.Set;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.wbsmarthome.internal.display.DisplayItemEvents;
import org.openhab.binding.wbsmarthome.internal.firmware.FirmwareServlet;
import org.openhab.binding.wbsmarthome.internal.hub.WbSmarthomeHub;
import org.openhab.core.events.EventPublisher;
import org.openhab.core.items.Item;
import org.openhab.core.items.ItemNotFoundException;
import org.openhab.core.items.ItemRegistry;
import org.openhab.core.items.events.ItemEventFactory;
import org.openhab.core.net.HttpServiceUtil;
import org.openhab.core.net.NetworkAddressService;
import org.openhab.core.storage.Storage;
import org.openhab.core.storage.StorageService;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingTypeUID;
import org.openhab.core.thing.binding.BaseThingHandlerFactory;
import org.openhab.core.thing.binding.ThingHandler;
import org.openhab.core.thing.binding.ThingHandlerFactory;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

/**
 * Creates the handlers of WB Smarthome devices.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
@Component(configurationPid = "binding.wbsmarthome", service = ThingHandlerFactory.class)
public class WbSmarthomeHandlerFactory extends BaseThingHandlerFactory {

    private static final Set<ThingTypeUID> SUPPORTED_THING_TYPES = Set.of(THING_TYPE_DEVICE);

    private final WbSmarthomeStateDescriptionProvider stateDescriptionProvider;
    private final WbSmarthomeHub hub;
    private final NetworkAddressService networkAddressService;
    private final Storage<String> storage;
    private final FirmwareServlet firmwareServlet;
    private final ItemRegistry itemRegistry;
    private final EventPublisher eventPublisher;
    private final DisplayItemEvents displayEvents;

    @Activate
    public WbSmarthomeHandlerFactory(@Reference WbSmarthomeStateDescriptionProvider stateDescriptionProvider,
            @Reference WbSmarthomeHub hub, @Reference NetworkAddressService networkAddressService,
            @Reference StorageService storageService, @Reference FirmwareServlet firmwareServlet,
            @Reference ItemRegistry itemRegistry, @Reference EventPublisher eventPublisher,
            @Reference DisplayItemEvents displayEvents) {
        this.firmwareServlet = firmwareServlet;
        this.itemRegistry = itemRegistry;
        this.eventPublisher = eventPublisher;
        this.displayEvents = displayEvents;
        this.stateDescriptionProvider = stateDescriptionProvider;
        this.hub = hub;
        this.networkAddressService = networkAddressService;
        this.storage = storageService.getStorage("wbsmarthome", String.class.getClassLoader());
    }

    /** ws:// URL of the hub endpoint in the local network, null if unknown */
    private @Nullable String hubUrl() {
        String ip = networkAddressService.getPrimaryIpv4HostAddress();
        int port = HttpServiceUtil.getHttpServicePort(bundleContext);
        return ip != null && port > 0 ? WbSmarthomeHub.url(ip, port) : null;
    }

    /** http:// address of openHAB in the local network (firmware downloads of the devices), null if unknown */
    private @Nullable String httpBase() {
        String ip = networkAddressService.getPrimaryIpv4HostAddress();
        int port = HttpServiceUtil.getHttpServicePort(bundleContext);
        return ip != null && port > 0 ? "http://" + ip + ":" + port : null;
    }

    private @Nullable Item item(String name) {
        try {
            return itemRegistry.getItem(name);
        } catch (ItemNotFoundException e) {
            return null;
        }
    }

    @Override
    public boolean supportsThingType(ThingTypeUID thingTypeUID) {
        return SUPPORTED_THING_TYPES.contains(thingTypeUID);
    }

    @Override
    protected @Nullable ThingHandler createHandler(Thing thing) {
        if (THING_TYPE_DEVICE.equals(thing.getThingTypeUID())) {
            return new WbSmarthomeHandler(thing, stateDescriptionProvider, hub, this::hubUrl, storage, firmwareServlet,
                    this::httpBase, displayEvents, this::item, (name, command) -> eventPublisher
                            .post(ItemEventFactory.createCommandEvent(name, command, "wbsmarthome:" + thing.getUID())));
        }
        return null;
    }
}
