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

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/**
 * Connection to one device: JSON-RPC 2.0 over a WebSocket on /rpc (WB Smarthome local API, version 1).
 *
 * Uses the HTTP client of the JDK, so the binding does not depend on the Jetty version of openHAB.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public class WbSmarthomeClient implements WebSocket.Listener {

    /** Callbacks, called from the WebSocket thread */
    public interface Listener {
        void onState(String entityId, @Nullable String channel, String value);

        void onEvent(String entityId, String event, @Nullable String value);

        void onDeviceChanged();

        void onDisconnected(String reason);
    }

    public static class RpcException extends Exception {
        private static final long serialVersionUID = 1L;
        public final int code;

        public RpcException(int code, String message) {
            super(message + " (" + code + ")");
            this.code = code;
        }
    }

    public static class AuthException extends IOException {
        private static final long serialVersionUID = 1L;

        public AuthException(String message) {
            super(message);
        }
    }

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final long PING_INTERVAL_S = 30;

    private final Logger logger = LoggerFactory.getLogger(WbSmarthomeClient.class);
    private final Gson gson = new Gson();
    private final HttpClient http;
    private final URI baseUri;
    private final String token;
    private final Listener listener;
    private final ScheduledExecutorService scheduler;
    private final AtomicInteger ids = new AtomicInteger();
    private final Map<Integer, CompletableFuture<JsonElement>> pending = new ConcurrentHashMap<>();
    private final StringBuilder partial = new StringBuilder();
    private final Object sendLock = new Object();

    private @Nullable WebSocket webSocket;
    private @Nullable ScheduledFuture<?> pingJob;
    private volatile boolean closing;

    public WbSmarthomeClient(String host, int port, String token, Listener listener,
            ScheduledExecutorService scheduler) {
        String h = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        this.baseUri = URI.create("http://" + h + ":" + port);
        this.token = token;
        this.listener = listener;
        this.scheduler = scheduler;
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    private HttpRequest.Builder authorized(HttpRequest.Builder builder) {
        return token.isEmpty() ? builder : builder.header("Authorization", "Bearer " + token);
    }

    /**
     * Checks the token with one POST /rpc (a wrong token gives 401 there, while the WebSocket is just closed),
     * then opens the WebSocket.
     */
    public void connect() throws IOException, InterruptedException {
        closing = false;
        String body = "{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"Device.GetInfo\"}";
        HttpRequest request = authorized(HttpRequest.newBuilder(baseUri.resolve("/rpc")).timeout(TIMEOUT)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))).build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 401) {
            throw new AuthException("token missing or wrong");
        }
        if (response.statusCode() != 200) {
            throw new IOException("POST /rpc: HTTP " + response.statusCode());
        }

        WebSocket.Builder builder = http.newWebSocketBuilder().connectTimeout(TIMEOUT);
        if (!token.isEmpty()) {
            builder.header("Authorization", "Bearer " + token);
        }
        URI wsUri = URI.create(baseUri.toString().replaceFirst("^http", "ws") + "/rpc");
        try {
            webSocket = builder.buildAsync(wsUri, this).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("WebSocket " + wsUri + ": " + e.getMessage(), e);
        }
        pingJob = scheduler.scheduleWithFixedDelay(this::ping, PING_INTERVAL_S, PING_INTERVAL_S, TimeUnit.SECONDS);
    }

    public void disconnect() {
        closing = true;
        ScheduledFuture<?> job = pingJob;
        if (job != null) {
            job.cancel(true);
            pingJob = null;
        }
        WebSocket ws = webSocket;
        webSocket = null;
        if (ws != null) {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").exceptionally(e -> null);
            ws.abort();
        }
        failPending("disconnected");
    }

    public boolean isConnected() {
        WebSocket ws = webSocket;
        return ws != null && !ws.isInputClosed() && !ws.isOutputClosed();
    }

    /** Sends a request and waits for the result. */
    public JsonElement call(String method, @Nullable JsonObject params)
            throws IOException, RpcException, InterruptedException {
        WebSocket ws = webSocket;
        if (ws == null) {
            throw new IOException("not connected");
        }
        int id = ids.incrementAndGet();
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", id);
        request.addProperty("method", method);
        if (params != null) {
            request.add("params", params);
        }
        CompletableFuture<JsonElement> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            synchronized (sendLock) {
                // java.net.http.WebSocket does not allow overlapping sends
                ws.sendText(gson.toJson(request), true).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            }
            return future.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RpcException rpc) {
                throw rpc;
            }
            throw new IOException(method + ": " + (cause != null ? cause.getMessage() : e.getMessage()), e);
        } catch (TimeoutException e) {
            throw new IOException(method + ": no response", e);
        } finally {
            pending.remove(id);
        }
    }

    public <T> T call(String method, @Nullable JsonObject params, Class<T> type)
            throws IOException, RpcException, InterruptedException {
        try {
            @Nullable
            T result = gson.fromJson(call(method, params), type);
            if (result == null) {
                throw new IOException(method + ": empty result");
            }
            return result;
        } catch (JsonParseException e) {
            throw new IOException(method + ": unexpected result", e);
        }
    }

    /** Entity.Command. The value is a String, Number, Boolean or JsonObject. */
    public void command(String entityId, @Nullable String channel, Object value)
            throws IOException, RpcException, InterruptedException {
        JsonObject params = new JsonObject();
        params.addProperty("id", entityId);
        if (channel != null) {
            params.addProperty("channel", channel);
        }
        if (value instanceof Number n) {
            params.addProperty("value", n);
        } else if (value instanceof Boolean b) {
            params.addProperty("value", b);
        } else if (value instanceof JsonElement json) {
            params.add("value", json);
        } else {
            params.addProperty("value", value.toString());
        }
        call("Entity.Command", params);
    }

    private void ping() {
        WebSocket ws = webSocket;
        if (ws != null) {
            synchronized (sendLock) {
                try {
                    ws.sendPing(ByteBuffer.allocate(0)).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                } catch (ExecutionException | TimeoutException e) {
                    logger.debug("Ping to {} failed: {}", baseUri, e.getMessage());
                    ws.abort();
                    closed("ping failed");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // WebSocket.Listener
    // ------------------------------------------------------------------
    @Override
    @NonNullByDefault({})
    public void onOpen(WebSocket ws) {
        ws.request(1);
    }

    @Override
    @NonNullByDefault({})
    public @Nullable CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
        partial.append(data);
        if (last) {
            String text = partial.toString();
            partial.setLength(0);
            try {
                JsonElement json = JsonParser.parseString(text);
                if (json.isJsonObject()) {
                    dispatch(json.getAsJsonObject());
                }
            } catch (JsonParseException | IllegalStateException e) {
                logger.debug("Invalid message from {}: {}", baseUri, text);
            } catch (RuntimeException e) {
                logger.warn("Error handling a message from {}: {}", baseUri, e.getMessage(), e);
            }
        }
        ws.request(1);
        return null;
    }

    @Override
    @NonNullByDefault({})
    public @Nullable CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
        closed("closed by the device (" + statusCode + ")");
        return null;
    }

    @Override
    @NonNullByDefault({})
    public void onError(WebSocket ws, Throwable error) {
        closed(String.valueOf(error.getMessage()));
    }

    private void closed(String reason) {
        boolean wasOpen = webSocket != null;
        webSocket = null;
        ScheduledFuture<?> job = pingJob;
        if (job != null) {
            job.cancel(false);
            pingJob = null;
        }
        failPending(reason);
        if (wasOpen && !closing) {
            listener.onDisconnected(reason);
        }
    }

    private void failPending(String reason) {
        pending.values().forEach(f -> f.completeExceptionally(new IOException(reason)));
        pending.clear();
    }

    private static @Nullable String string(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    private void dispatch(JsonObject msg) {
        JsonElement id = msg.get("id");
        if (id != null && id.isJsonPrimitive() && id.getAsJsonPrimitive().isNumber()
                && (msg.has("result") || msg.has("error"))) {
            CompletableFuture<JsonElement> future = pending.remove(id.getAsInt());
            if (future != null) {
                JsonElement error = msg.get("error");
                if (error != null && error.isJsonObject()) {
                    JsonObject err = error.getAsJsonObject();
                    JsonElement code = err.get("code");
                    String message = string(err, "message");
                    future.completeExceptionally(new RpcException(code != null ? code.getAsInt() : 0,
                            message != null ? message : "error"));
                } else {
                    future.complete(msg.get("result"));
                }
            }
            return;
        }
        String method = string(msg, "method");
        JsonElement p = msg.get("params");
        JsonObject params = p != null && p.isJsonObject() ? p.getAsJsonObject() : new JsonObject();
        if ("NotifyState".equals(method)) {
            String entity = string(params, "id");
            String value = string(params, "value");
            if (entity != null && value != null) {
                listener.onState(entity, string(params, "channel"), value);
            }
        } else if ("NotifyEvent".equals(method)) {
            String entity = string(params, "id");
            String event = string(params, "event");
            if (entity != null && event != null) {
                listener.onEvent(entity, event, string(params, "value"));
            }
        } else if ("NotifyDevice".equals(method)) {
            listener.onDeviceChanged();
        }
    }
}
