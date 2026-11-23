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
 * JSON-RPC 2.0 with one device (WB Smarthome local API, protocol 1.1).
 *
 * The connection is either opened by the binding ({@link #connect()}, JDK HTTP client, so the binding does not
 * depend on the Jetty version of openHAB) or opened by the device to the hub endpoint of openHAB
 * ({@link #attach(Link)}, sleeping devices). Requests, responses and notifications are the same on both.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public class WbSmarthomeClient {

    /** Callbacks, called from the connection's thread: never block in them */
    public interface Listener {
        void onState(String entityId, @Nullable String channel, String value);

        void onEvent(String entityId, String event, @Nullable String value);

        void onDeviceChanged();

        /** NotifyWake of a device that connected to the hub */
        default void onWake(JsonObject params) {
        }

        /** NotifyUpdate: progress of a firmware update (protocol section 14) */
        default void onUpdate(String state, int progress, @Nullable String error) {
        }

        /** Notification of the application, e.g. Display.Request (methods with a prefix, not Notify*) */
        default void onNotification(String method, JsonObject params) {
        }

        void onDisconnected(String reason);
    }

    /** One WebSocket, whoever opened it */
    public interface Link {
        void send(String text) throws IOException;

        void close();

        boolean isOpen();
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
    private final Object sendLock = new Object();

    private volatile @Nullable Link link;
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

    // ------------------------------------------------------------------
    // Connection opened by the binding
    // ------------------------------------------------------------------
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
        JdkLink jdk = new JdkLink();
        try {
            jdk.ws = builder.buildAsync(wsUri, jdk).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("WebSocket " + wsUri + ": " + e.getMessage(), e);
        }
        replaceLink(jdk);
        pingJob = scheduler.scheduleWithFixedDelay(jdk::ping, PING_INTERVAL_S, PING_INTERVAL_S, TimeUnit.SECONDS);
    }

    // ------------------------------------------------------------------
    // Connection opened by the device (hub endpoint)
    // ------------------------------------------------------------------
    /** Use a connection the device opened to the hub. Feed its messages to {@link #onMessage(Link, String)}. */
    public void attach(Link hubLink) {
        closing = false;
        replaceLink(hubLink);
    }

    private void replaceLink(Link newLink) {
        Link old = link;
        link = newLink;
        if (old != null && old != newLink) {
            old.close();
        }
    }

    public void disconnect() {
        closing = true;
        ScheduledFuture<?> job = pingJob;
        if (job != null) {
            job.cancel(true);
            pingJob = null;
        }
        Link l = link;
        link = null;
        if (l != null) {
            l.close();
        }
        failPending("disconnected");
    }

    public boolean isConnected() {
        Link l = link;
        return l != null && l.isOpen();
    }

    /** A text message of {@code from} arrived. */
    public void onMessage(Link from, String text) {
        if (from != link) {
            return;
        }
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

    /** {@code from} was closed. */
    public void onClosed(Link from, String reason) {
        if (from != link) {
            return;
        }
        link = null;
        ScheduledFuture<?> job = pingJob;
        if (job != null) {
            job.cancel(false);
            pingJob = null;
        }
        failPending(reason);
        if (!closing) {
            listener.onDisconnected(reason);
        }
    }

    // ------------------------------------------------------------------
    // Requests
    // ------------------------------------------------------------------
    /** Sends a request and waits for the result. */
    public JsonElement call(String method, @Nullable JsonObject params)
            throws IOException, RpcException, InterruptedException {
        Link l = link;
        if (l == null) {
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
                l.send(gson.toJson(request));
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

    /** Entity.Command. The value is a String, Number, Boolean or JsonElement. */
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

    /** Hub.SetConfig: the device connects to {@code server} on every wake-up (protocol section 13.2). */
    public void setHub(String server, String hubToken, @Nullable String authorization)
            throws IOException, RpcException, InterruptedException {
        JsonObject params = new JsonObject();
        params.addProperty("server", server);
        params.addProperty("token", hubToken);
        params.addProperty("enable", true);
        if (authorization != null) {
            params.addProperty("authorization", authorization);
        }
        call("Hub.SetConfig", params);
    }

    // ------------------------------------------------------------------
    // Messages
    // ------------------------------------------------------------------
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
                    future.completeExceptionally(
                            new RpcException(code != null ? code.getAsInt() : 0, message != null ? message : "error"));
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
        } else if ("NotifyWake".equals(method)) {
            listener.onWake(params);
        } else if ("NotifyUpdate".equals(method)) {
            String state = string(params, "state");
            JsonElement progress = params.get("progress");
            if (state != null) {
                int percent = progress != null && progress.isJsonPrimitive() && progress.getAsJsonPrimitive().isNumber()
                        ? progress.getAsInt()
                        : 0;
                listener.onUpdate(state, percent, string(params, "error"));
            }
        } else if (method != null && method.indexOf('.') > 0 && !method.startsWith("Notify")) {
            listener.onNotification(method, params);
        }
    }

    // ------------------------------------------------------------------
    // JDK WebSocket (connection opened by the binding)
    // ------------------------------------------------------------------
    private class JdkLink implements Link, WebSocket.Listener {
        @Nullable
        WebSocket ws;
        private final StringBuilder partial = new StringBuilder();

        @Override
        public void send(String text) throws IOException {
            WebSocket w = ws;
            if (w == null) {
                throw new IOException("not connected");
            }
            try {
                // java.net.http.WebSocket does not allow overlapping sends (callers hold sendLock)
                w.sendText(text, true).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            } catch (ExecutionException | TimeoutException e) {
                throw new IOException("send: " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
        }

        @Override
        public void close() {
            WebSocket w = ws;
            if (w != null) {
                w.sendClose(WebSocket.NORMAL_CLOSURE, "bye").exceptionally(e -> null);
                w.abort();
            }
        }

        @Override
        public boolean isOpen() {
            WebSocket w = ws;
            return w != null && !w.isInputClosed() && !w.isOutputClosed();
        }

        void ping() {
            WebSocket w = ws;
            if (w == null) {
                return;
            }
            synchronized (sendLock) {
                try {
                    w.sendPing(ByteBuffer.allocate(0)).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                } catch (ExecutionException | TimeoutException e) {
                    logger.debug("Ping to {} failed: {}", baseUri, e.getMessage());
                    w.abort();
                    onClosed(this, "ping failed");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        @NonNullByDefault({})
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        @NonNullByDefault({})
        public @Nullable CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                String text = partial.toString();
                partial.setLength(0);
                onMessage(this, text);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        @NonNullByDefault({})
        public @Nullable CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            onClosed(this, "closed by the device (" + statusCode + ")");
            return null;
        }

        @Override
        @NonNullByDefault({})
        public void onError(WebSocket webSocket, Throwable error) {
            onClosed(this, String.valueOf(error.getMessage()));
        }
    }
}
