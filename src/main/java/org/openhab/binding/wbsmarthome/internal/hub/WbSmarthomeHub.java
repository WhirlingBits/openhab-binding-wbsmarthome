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
package org.openhab.binding.wbsmarthome.internal.hub;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.ws.rs.core.SecurityContext;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.jetty.websocket.servlet.ServletUpgradeRequest;
import org.eclipse.jetty.websocket.servlet.ServletUpgradeResponse;
import org.openhab.core.io.websocket.WebSocketAdapter;
import org.osgi.service.component.annotations.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;

/**
 * Hub endpoint {@code ws://<openhab>:8080/ws/wbsmarthome}: devices connect to openHAB on every wake-up
 * (protocol section 13.2). The device is identified by its NotifyWake and authenticated with the token in the
 * header {@code X-WB-Hub-Token} that the binding created for it.
 *
 * openHAB authenticates WebSocket requests itself: either the "implicit user role" is enabled (default) or the
 * device sends an openHAB API token as Authorization header (thing parameter {@code openhabToken}).
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
@Component(service = { WebSocketAdapter.class, WbSmarthomeHub.class })
public class WbSmarthomeHub implements WebSocketAdapter {

    public static final String ADAPTER_ID = "wbsmarthome";
    public static final String TOKEN_HEADER = "X-WB-Hub-Token";

    /** The handler of one device */
    public interface Device {
        /** The device connected to the hub (called from a Jetty thread: do not block) */
        void attach(HubSocket socket, JsonObject wake);

        /** The device announced itself with mDNS and can be reached now */
        void wakeHint(String host, int port);
    }

    private record Registration(String token, Device device) {
    }

    private final Logger logger = LoggerFactory.getLogger(WbSmarthomeHub.class);
    private final Map<String, Registration> devices = new ConcurrentHashMap<>();

    @Override
    public String getId() {
        return ADAPTER_ID;
    }

    @Override
    public @Nullable Object createWebSocket(ServletUpgradeRequest request, ServletUpgradeResponse response,
            SecurityContext securityContext) {
        String token = request.getHeader(TOKEN_HEADER);
        String remote = request.getRemoteAddress();
        return new HubSocket(this, token != null ? token : "", remote != null ? remote : "?");
    }

    public void register(String deviceId, String token, Device device) {
        devices.put(deviceId, new Registration(token, device));
    }

    public void unregister(String deviceId, Device device) {
        devices.computeIfPresent(deviceId, (id, reg) -> reg.device() == device ? null : reg);
    }

    public void wakeHint(String deviceId, String host, int port) {
        Registration reg = devices.get(deviceId);
        if (reg != null) {
            reg.device().wakeHint(host, port);
        }
    }

    /** First message of a socket was a NotifyWake: hand the socket to the device's handler. */
    boolean accept(String deviceId, String token, HubSocket socket, JsonObject wake) {
        Registration reg = devices.get(deviceId);
        if (reg == null) {
            logger.info("Unknown device {} connected from {}", deviceId, socket.remote());
            return false;
        }
        if (!MessageDigest.isEqual(reg.token().getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8))) {
            logger.warn("Device {} from {} sent a wrong hub token", deviceId, socket.remote());
            return false;
        }
        reg.device().attach(socket, wake);
        return true;
    }

    /** ws:// URL of the endpoint for a given host and HTTP port of openHAB */
    public static String url(String host, int port) {
        return "ws://" + host + ":" + port + "/ws/" + ADAPTER_ID;
    }

    /** Value of the Authorization header for an openHAB API token, null if none */
    public static @Nullable String authorization(String openhabToken) {
        return openhabToken.isBlank() ? null : "Bearer " + openhabToken.trim();
    }
}
