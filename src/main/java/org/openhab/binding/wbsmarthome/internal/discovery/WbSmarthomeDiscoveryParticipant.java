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
package org.openhab.binding.wbsmarthome.internal.discovery;

import static org.openhab.binding.wbsmarthome.internal.WbSmarthomeBindingConstants.*;

import java.net.Inet4Address;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import javax.jmdns.ServiceInfo;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.config.discovery.DiscoveryResult;
import org.openhab.core.config.discovery.DiscoveryResultBuilder;
import org.openhab.core.config.discovery.mdns.MDNSDiscoveryParticipant;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingTypeUID;
import org.openhab.core.thing.ThingUID;
import org.openhab.binding.wbsmarthome.internal.hub.WbSmarthomeHub;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Finds devices by their mDNS service {@code _wb-smarthome._tcp}.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
@Component(service = MDNSDiscoveryParticipant.class, configurationPid = "discovery.wbsmarthome")
public class WbSmarthomeDiscoveryParticipant implements MDNSDiscoveryParticipant {

    private final Logger logger = LoggerFactory.getLogger(WbSmarthomeDiscoveryParticipant.class);
    private final WbSmarthomeHub hub;

    @Activate
    public WbSmarthomeDiscoveryParticipant(@Reference WbSmarthomeHub hub) {
        this.hub = hub;
    }

    @Override
    public Set<ThingTypeUID> getSupportedThingTypeUIDs() {
        return Set.of(THING_TYPE_DEVICE);
    }

    @Override
    public String getServiceType() {
        return SERVICE_TYPE;
    }

    @Override
    public @Nullable ThingUID getThingUID(ServiceInfo service) {
        String id = service.getPropertyString("id");
        if (id == null || id.isBlank() || !id.matches("[a-z0-9_]+")) {
            return null;
        }
        return new ThingUID(THING_TYPE_DEVICE, id);
    }

    @Override
    public @Nullable DiscoveryResult createResult(ServiceInfo service) {
        ThingUID uid = getThingUID(service);
        if (uid == null) {
            return null;
        }
        String api = service.getPropertyString("api");
        if (api != null && api.matches("\\d+") && Integer.parseInt(api) > API_VERSION) {
            logger.info("{} uses API version {}, this binding supports {}", uid, api, API_VERSION);
            return null;
        }
        Inet4Address[] addresses = service.getInet4Addresses();
        if (addresses.length == 0) {
            return null;
        }
        // A known device announced itself: it is awake now (sleeping devices without hub connection)
        hub.wakeHint(uid.getId(), addresses[0].getHostAddress(), service.getPort());

        Map<String, Object> properties = new HashMap<>();
        properties.put(CONFIG_HOST, addresses[0].getHostAddress());
        properties.put(CONFIG_PORT, service.getPort());
        properties.put(PROPERTY_ID, uid.getId());
        String model = service.getPropertyString("model");
        if (model != null) {
            properties.put(Thing.PROPERTY_MODEL_ID, model);
        }
        String label = service.getName();
        if ("1".equals(service.getPropertyString("auth"))) {
            label += " (token required)";
        }
        return DiscoveryResultBuilder.create(uid).withProperties(properties).withRepresentationProperty(PROPERTY_ID)
                .withLabel(label).build();
    }
}
