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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.jetty.websocket.api.RemoteEndpoint;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.servlet.ServletUpgradeRequest;
import org.eclipse.jetty.websocket.servlet.ServletUpgradeResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openhab.binding.wbsmarthome.internal.api.WbSmarthomeClient;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Connections that devices open to the hub endpoint (protocol section 13.2).
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public class WbSmarthomeHubTest {

    private static final String WAKE = "{\"jsonrpc\":\"2.0\",\"method\":\"NotifyWake\",\"params\":{\"id\":\"sensor_7\","
            + "\"api\":1,\"sleep\":300,\"reason\":\"timer\",\"entities_hash\":\"0badc0de\",\"states\":[]}}";

    private final WbSmarthomeHub hub = new WbSmarthomeHub();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final List<String> sent = new CopyOnWriteArrayList<>();
    private @Nullable HubSocket attachedSocket;
    private @Nullable JsonObject attachedWake;
    private int wakeHints;

    private final WbSmarthomeHub.Device device = new WbSmarthomeHub.Device() {
        @Override
        public void attach(HubSocket socket, JsonObject wake) {
            attachedSocket = socket;
            attachedWake = wake;
        }

        @Override
        public void wakeHint(String host, int port) {
            wakeHints++;
        }
    };

    private Session session = mock(Session.class);

    @BeforeEach
    public void setUp() throws Exception {
        RemoteEndpoint remote = mock(RemoteEndpoint.class);
        doAnswer(inv -> {
            sent.add(inv.getArgument(0));
            return null;
        }).when(remote).sendString(anyString());
        session = mock(Session.class);
        when(session.getRemote()).thenReturn(remote);
        when(session.isOpen()).thenReturn(true);
        hub.register("sensor_7", "s3cret", device);
    }

    @AfterEach
    public void tearDown() {
        scheduler.shutdownNow();
    }

    private HubSocket connect(@Nullable String token) {
        ServletUpgradeRequest request = mock(ServletUpgradeRequest.class);
        when(request.getHeader(WbSmarthomeHub.TOKEN_HEADER)).thenReturn(token);
        when(request.getRemoteAddress()).thenReturn("192.168.1.77");
        HubSocket socket = (HubSocket) hub.createWebSocket(request, mock(ServletUpgradeResponse.class),
                mock(javax.ws.rs.core.SecurityContext.class));
        assertNotNull(socket);
        socket.onConnect(session);
        return socket;
    }

    @Test
    public void acceptsTheDeviceWithItsToken() {
        HubSocket socket = connect("s3cret");
        socket.onText(WAKE);
        assertSame(socket, attachedSocket);
        JsonObject wake = attachedWake;
        assertNotNull(wake);
        assertEquals("0badc0de", wake.get("entities_hash").getAsString());
        verify(session, never()).close();
    }

    @Test
    public void rejectsAWrongOrMissingToken() {
        connect("forged").onText(WAKE);
        connect(null).onText(WAKE);
        assertNull(attachedSocket);
        verify(session, times(2)).close();
    }

    @Test
    public void rejectsUnknownDevicesAndOtherFirstMessages() {
        connect("s3cret").onText(WAKE.replace("sensor_7", "other_1"));
        connect("s3cret").onText("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"Device.GetInfo\"}");
        connect("s3cret").onText("not json");
        assertNull(attachedSocket);
        verify(session, times(3)).close();
    }

    @Test
    public void unregisterOnlyRemovesTheOwnRegistration() {
        WbSmarthomeHub.Device other = mock(WbSmarthomeHub.Device.class);
        hub.unregister("sensor_7", other);
        hub.wakeHint("sensor_7", "192.168.1.77", 80);
        assertEquals(1, wakeHints);
        hub.unregister("sensor_7", device);
        hub.wakeHint("sensor_7", "192.168.1.77", 80);
        assertEquals(1, wakeHints);
    }

    @Test
    public void requestsAndNotificationsOverTheDevicesConnection() throws Exception {
        List<String> states = new CopyOnWriteArrayList<>();
        WbSmarthomeClient client = new WbSmarthomeClient("192.168.1.77", 80, "", new WbSmarthomeClient.Listener() {
            @Override
            public void onState(String entityId, @Nullable String channel, String value) {
                states.add(entityId + "=" + value);
            }

            @Override
            public void onEvent(String entityId, String event, @Nullable String value) {
            }

            @Override
            public void onDeviceChanged() {
            }

            @Override
            public void onDisconnected(String reason) {
            }
        }, scheduler);

        HubSocket socket = connect("s3cret");
        socket.onText(WAKE);
        socket.bind(client);
        client.attach(socket);
        assertTrue(client.isConnected());

        // the hub sends a queued command, the device answers over the same connection
        CompletableFuture<@Nullable Void> call = CompletableFuture.runAsync(() -> {
            try {
                client.command("pump", null, "ON");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        long deadline = System.currentTimeMillis() + 3000;
        while (sent.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, sent.size());
        JsonObject request = JsonParser.parseString(sent.get(0)).getAsJsonObject();
        assertEquals("Entity.Command", request.get("method").getAsString());
        JsonElement id = request.get("id");
        socket.onText("{\"jsonrpc\":\"2.0\",\"method\":\"NotifyState\",\"params\":{\"id\":\"pump\",\"channel\":null,"
                + "\"value\":\"ON\"}}");
        socket.onText("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{}}");
        call.get(3, TimeUnit.SECONDS);
        assertEquals(List.of("pump=ON"), states);

        // the device goes to sleep
        socket.onClose(1000, "bye");
        assertFalse(client.isConnected());
    }
}
