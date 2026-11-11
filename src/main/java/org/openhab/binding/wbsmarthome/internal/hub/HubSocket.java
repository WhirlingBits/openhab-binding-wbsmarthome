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

import java.io.IOException;
import java.time.Duration;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketClose;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketConnect;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketError;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketMessage;
import org.eclipse.jetty.websocket.api.annotations.WebSocket;
import org.openhab.binding.wbsmarthome.internal.api.WbSmarthomeClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/**
 * One connection a device opened to the hub endpoint. The first message must be NotifyWake; afterwards the
 * messages go to the {@link WbSmarthomeClient} of the device's handler.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
@WebSocket
public class HubSocket implements WbSmarthomeClient.Link {

    private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(5);

    private final Logger logger = LoggerFactory.getLogger(HubSocket.class);
    private final WbSmarthomeHub hub;
    private final String token;
    private final String remote;
    private volatile @Nullable Session session;
    private volatile @Nullable WbSmarthomeClient client;
    private volatile boolean identified;

    HubSocket(WbSmarthomeHub hub, String token, String remote) {
        this.hub = hub;
        this.token = token;
        this.remote = remote;
    }

    public String remote() {
        return remote;
    }

    /** Called by the handler in {@link WbSmarthomeHub.Device#attach} */
    public void bind(WbSmarthomeClient client) {
        this.client = client;
    }

    @OnWebSocketConnect
    public void onConnect(Session session) {
        this.session = session;
        session.setIdleTimeout(IDLE_TIMEOUT.toMillis());
    }

    @OnWebSocketMessage
    public void onText(String message) {
        if (!identified) {
            JsonObject wake = parseWake(message);
            String id = wake != null && wake.get("id") != null && wake.get("id").isJsonPrimitive()
                    ? wake.get("id").getAsString()
                    : null;
            if (wake == null || id == null || !hub.accept(id, token, this, wake)) {
                logger.debug("Closing hub connection from {}: no valid NotifyWake", remote);
                close();
                return;
            }
            identified = true;
            return;
        }
        WbSmarthomeClient c = client;
        if (c != null) {
            c.onMessage(this, message);
        }
    }

    @OnWebSocketClose
    public void onClose(int statusCode, @Nullable String reason) {
        session = null;
        WbSmarthomeClient c = client;
        if (c != null) {
            c.onClosed(this, "device closed the hub connection (" + statusCode + ")");
        }
    }

    @OnWebSocketError
    public void onError(@Nullable Throwable error) {
        logger.debug("Hub connection from {}: {}", remote, error != null ? error.getMessage() : "error");
    }

    private static @Nullable JsonObject parseWake(String message) {
        try {
            JsonElement json = JsonParser.parseString(message);
            if (!json.isJsonObject()) {
                return null;
            }
            JsonObject obj = json.getAsJsonObject();
            JsonElement method = obj.get("method");
            JsonElement params = obj.get("params");
            if (method == null || !method.isJsonPrimitive() || !"NotifyWake".equals(method.getAsString())
                    || params == null || !params.isJsonObject()) {
                return null;
            }
            return params.getAsJsonObject();
        } catch (JsonParseException | IllegalStateException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // WbSmarthomeClient.Link
    // ------------------------------------------------------------------
    @Override
    public void send(String text) throws IOException {
        Session s = session;
        if (s == null || !s.isOpen()) {
            throw new IOException("hub connection closed");
        }
        s.getRemote().sendString(text);
    }

    @Override
    public void close() {
        Session s = session;
        if (s != null) {
            s.close();
        }
    }

    @Override
    public boolean isOpen() {
        Session s = session;
        return s != null && s.isOpen();
    }
}
