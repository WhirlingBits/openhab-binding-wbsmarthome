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

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.wbsmarthome.internal.ChannelMapper.Kind;
import org.openhab.binding.wbsmarthome.internal.ChannelMapper.Spec;
import org.openhab.binding.wbsmarthome.internal.ChannelMapper.Target;
import org.openhab.binding.wbsmarthome.internal.api.WbDtos;
import org.openhab.binding.wbsmarthome.internal.api.WbSmarthomeClient;
import org.openhab.binding.wbsmarthome.internal.hub.HubSocket;
import org.openhab.binding.wbsmarthome.internal.hub.WbSmarthomeHub;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.storage.Storage;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.binding.BaseThingHandler;
import org.openhab.core.thing.binding.builder.ChannelBuilder;
import org.openhab.core.thing.binding.builder.ThingBuilder;
import org.openhab.core.thing.type.ChannelKind;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;

/**
 * Handler of one WB Smarthome device. The channels are created from the device's own description
 * (Device.GetEntities) and updated by its notifications.
 *
 * Always-on devices: the binding connects to the device. Sleeping (battery) devices (protocol section 13): the
 * device connects to the hub endpoint of openHAB on every wake-up; in between the thing stays ONLINE until a
 * wake-up is missed, and commands are queued until the next wake-up.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public class WbSmarthomeHandler extends BaseThingHandler implements WbSmarthomeClient.Listener, WbSmarthomeHub.Device {

    private static final int[] RECONNECT_DELAYS_S = { 1, 2, 5, 10, 30, 60 };

    private final Logger logger = LoggerFactory.getLogger(WbSmarthomeHandler.class);
    private final Gson gson = new Gson();
    private final WbSmarthomeStateDescriptionProvider stateDescriptionProvider;
    private final WbSmarthomeHub hub;
    private final Supplier<@Nullable String> hubUrl;
    private final Storage<String> storage;

    private WbSmarthomeConfiguration config = new WbSmarthomeConfiguration();
    private @Nullable WbSmarthomeClient client;
    private @Nullable ScheduledFuture<?> reconnectJob;
    private @Nullable ScheduledFuture<?> graceJob;
    private int reconnectAttempt;
    private volatile boolean disposed;

    /** sleeping devices: wake-up period in seconds, 0: always on */
    private volatile int sleepPeriod;
    private volatile long lastSeenMs;
    private volatile @Nullable String entitiesHash;
    private volatile List<WbDtos.Entity> entityList = List.of();
    private @Nullable String deviceId;

    /** channel id -> spec */
    private volatile Map<String, Spec> specs = Map.of();
    /** entity id -> specs of the entity */
    private volatile Map<String, List<Spec>> specsByEntity = Map.of();
    /** last values, key: entity id + "/" + channel */
    private final Map<String, String> values = new ConcurrentHashMap<>();
    private record QueuedCommand(String entityId, @Nullable String channel, Object value) {
    }

    /** commands for a sleeping device, key: entity id + "/" + channel, the newest value wins */
    private final Map<String, QueuedCommand> queued = new LinkedHashMap<>();

    private final Object syncLock = new Object();
    private boolean syncing;
    private final List<String[]> buffered = new ArrayList<>();

    public WbSmarthomeHandler(Thing thing, WbSmarthomeStateDescriptionProvider stateDescriptionProvider,
            WbSmarthomeHub hub, Supplier<@Nullable String> hubUrl, Storage<String> storage) {
        super(thing);
        this.stateDescriptionProvider = stateDescriptionProvider;
        this.hub = hub;
        this.hubUrl = hubUrl;
        this.storage = storage;
    }

    private boolean sleeping() {
        return sleepPeriod > 0;
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------
    @Override
    public void initialize() {
        config = getConfigAs(WbSmarthomeConfiguration.class);
        if (config.host.isBlank()) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR, "@text/offline.no-host");
            return;
        }
        disposed = false;
        client = new WbSmarthomeClient(config.host, config.port, config.token, this, scheduler);
        restore();
        String id = deviceId;
        if (id != null && !config.hubToken.isBlank()) {
            hub.register(id, config.hubToken, this);
        }
        if (sleeping() && !specs.isEmpty()) {
            // Do not try to reach it: it connects to the hub (or announces itself) when it wakes up
            lastSeenMs = Math.max(lastSeenMs, System.currentTimeMillis() - 1000);
            updateStatus(ThingStatus.ONLINE, ThingStatusDetail.NONE, "@text/online.sleeping");
            scheduleGraceCheck();
            return;
        }
        updateStatus(ThingStatus.UNKNOWN);
        scheduler.execute(this::connect);
    }

    @Override
    public void dispose() {
        disposed = true;
        cancel(reconnectJob);
        reconnectJob = null;
        cancel(graceJob);
        graceJob = null;
        String id = deviceId;
        if (id != null) {
            hub.unregister(id, this);
        }
        save();
        WbSmarthomeClient c = client;
        client = null;
        if (c != null) {
            c.disconnect();
        }
        stateDescriptionProvider.removeThing(getThing().getUID());
        super.dispose();
    }

    private static void cancel(@Nullable ScheduledFuture<?> job) {
        if (job != null) {
            job.cancel(true);
        }
    }

    /** Connection opened by the binding (always-on devices, setup and wake hints of sleeping devices) */
    private synchronized void connect() {
        WbSmarthomeClient c = client;
        if (disposed || c == null || c.isConnected()) {
            return;
        }
        try {
            c.connect();
            sync(c);
            reconnectAttempt = 0;
            if (sleeping()) {
                configureHub(c);
                afterWake(c, true);
            }
            updateStatus(ThingStatus.ONLINE);
        } catch (WbSmarthomeClient.AuthException e) {
            c.disconnect();
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR, "@text/offline.invalid-token");
        } catch (UnsupportedApiException e) {
            c.disconnect();
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR, e.getMessage());
        } catch (IOException | WbSmarthomeClient.RpcException e) {
            c.disconnect();
            if (sleeping() && !specs.isEmpty()) {
                logger.debug("{} is asleep again: {}", config.host, e.getMessage());
                return;
            }
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, e.getMessage());
            scheduleReconnect();
        } catch (InterruptedException e) {
            c.disconnect();
            Thread.currentThread().interrupt();
        }
    }

    private void scheduleReconnect() {
        if (disposed || sleeping()) {
            return; // sleeping devices are reached when they wake up
        }
        ScheduledFuture<?> job = reconnectJob;
        if (job != null && !job.isDone()) {
            return;
        }
        int delay = RECONNECT_DELAYS_S[Math.min(reconnectAttempt, RECONNECT_DELAYS_S.length - 1)];
        reconnectAttempt++;
        logger.debug("Reconnecting to {} in {} s", config.host, delay);
        reconnectJob = scheduler.schedule(this::connect, delay, TimeUnit.SECONDS);
    }

    private static class UnsupportedApiException extends Exception {
        private static final long serialVersionUID = 1L;

        UnsupportedApiException(String message) {
            super(message);
        }
    }

    // ------------------------------------------------------------------
    // Sleeping devices
    // ------------------------------------------------------------------
    /** The device is awake and connected by the binding: let it connect to openHAB from now on. */
    private void configureHub(WbSmarthomeClient c) throws IOException, WbSmarthomeClient.RpcException,
            InterruptedException {
        String url = hubUrl.get();
        String id = deviceId;
        if (url == null || id == null) {
            logger.warn("{} sleeps between wake-ups, but the address of openHAB is unknown: it is only reached "
                    + "when it announces itself with mDNS", config.host);
            return;
        }
        String token = config.hubToken;
        if (token.isBlank()) {
            byte[] random = new byte[24];
            new SecureRandom().nextBytes(random);
            token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            Configuration cfg = editConfiguration();
            cfg.put(CONFIG_HUB_TOKEN, token);
            updateConfiguration(cfg);
            config.hubToken = token;
        }
        // Always set it: the device does not reveal its token
        c.setHub(url, token, WbSmarthomeHub.authorization(config.openhabToken));
        hub.register(id, token, this);
        logger.info("{} connects to {} on every wake-up", id, url);
    }

    /**
     * Deliver queued commands and let the device sleep. {@code ownConnection}: the binding opened the connection
     * and closes it, because a device in deep sleep cannot close it (it would only time out).
     */
    private void afterWake(WbSmarthomeClient c, boolean ownConnection) throws IOException,
            WbSmarthomeClient.RpcException, InterruptedException {
        List<QueuedCommand> commands;
        synchronized (queued) {
            commands = new ArrayList<>(queued.values());
            queued.clear();
        }
        for (QueuedCommand cmd : commands) {
            try {
                c.command(cmd.entityId(), cmd.channel(), cmd.value());
            } catch (WbSmarthomeClient.RpcException e) {
                logger.warn("Queued command {} for {} rejected: {}", cmd.value(), cmd.entityId(), e.getMessage());
            }
        }
        if (sleeping()) {
            c.call("Device.Sleep", null);
            if (ownConnection) {
                c.disconnect();
            }
        }
        save();
    }

    @Override
    public void attach(HubSocket socket, JsonObject wake) {
        WbSmarthomeClient c = client;
        if (c == null || disposed) {
            socket.close();
            return;
        }
        socket.bind(c);
        c.attach(socket);
        onWake(wake);
        scheduler.execute(() -> {
            try {
                String hash = string(wake, "entities_hash");
                if (hash == null || !hash.equals(entitiesHash) || specs.isEmpty()) {
                    WbDtos.DeviceInfo info = c.call("Device.GetInfo", null, WbDtos.DeviceInfo.class);
                    WbDtos.EntitiesResult entities = c.call("Device.GetEntities", null, WbDtos.EntitiesResult.class);
                    updateProperties(info);
                    updateChannels(Objects.requireNonNullElse(entities.entities, List.of()));
                    for (Map.Entry<String, String> v : new HashMap<>(values).entrySet()) {
                        String[] key = v.getKey().split("/", 2);
                        applyState(key[0], "null".equals(key[1]) ? null : key[1], v.getValue());
                    }
                }
                afterWake(c, false);
            } catch (IOException | WbSmarthomeClient.RpcException e) {
                logger.debug("Wake handling of {} stopped: {}", config.host, e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    @Override
    public void onWake(JsonObject wake) {
        lastSeenMs = System.currentTimeMillis();
        JsonElement sleep = wake.get("sleep");
        if (sleep != null && sleep.isJsonPrimitive()) {
            sleepPeriod = sleep.getAsInt();
        }
        JsonElement states = wake.get("states");
        if (states != null && states.isJsonArray()) {
            for (JsonElement e : states.getAsJsonArray()) {
                if (e.isJsonObject()) {
                    JsonObject s = e.getAsJsonObject();
                    String id = string(s, "id");
                    String value = string(s, "value");
                    if (id != null && value != null) {
                        applyState(id, string(s, "channel"), value);
                    }
                }
            }
        }
        logger.debug("{} woke up ({})", config.host, string(wake, "reason"));
        updateStatus(ThingStatus.ONLINE);
        scheduleGraceCheck();
    }

    @Override
    public void wakeHint(String host, int port) {
        WbSmarthomeClient c = client;
        if (c != null && !c.isConnected() && !disposed) {
            scheduler.execute(this::connect);
        }
    }

    private void scheduleGraceCheck() {
        cancel(graceJob);
        if (!sleeping() || disposed) {
            return;
        }
        long graceMs = (long) (sleepPeriod * SLEEP_GRACE_FACTOR * 1000) + SLEEP_GRACE_SECONDS * 1000L;
        long delay = Math.max(1000, lastSeenMs + graceMs - System.currentTimeMillis());
        graceJob = scheduler.schedule(() -> {
            WbSmarthomeClient c = client;
            if ((c == null || !c.isConnected()) && System.currentTimeMillis() - lastSeenMs >= graceMs) {
                updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, "@text/offline.missed-wakeup");
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    private static @Nullable String string(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    // ------------------------------------------------------------------
    // Stored description (needed while a sleeping device sleeps, e.g. after a restart of openHAB)
    // ------------------------------------------------------------------
    private static class Snapshot {
        @Nullable
        String id;
        int sleep;
        @Nullable
        String entitiesHash;
        long lastSeen;
        @Nullable
        List<WbDtos.Entity> entities;
        @Nullable
        Map<String, String> values;
    }

    private void save() {
        Snapshot s = new Snapshot();
        s.id = deviceId;
        s.sleep = sleepPeriod;
        s.entitiesHash = entitiesHash;
        s.lastSeen = lastSeenMs;
        s.entities = entityList;
        s.values = new HashMap<>(values);
        storage.put(getThing().getUID().getAsString(), gson.toJson(s));
    }

    private void restore() {
        String json = storage.get(getThing().getUID().getAsString());
        deviceId = getThing().getProperties().get(PROPERTY_ID);
        if (json == null) {
            return;
        }
        try {
            Snapshot s = gson.fromJson(json, Snapshot.class);
            if (s == null) {
                return;
            }
            if (s.id != null) {
                deviceId = s.id;
            }
            sleepPeriod = s.sleep;
            entitiesHash = s.entitiesHash;
            lastSeenMs = s.lastSeen;
            List<WbDtos.Entity> entities = s.entities;
            if (entities != null && !entities.isEmpty()) {
                updateChannels(entities);
            }
            Map<String, String> v = s.values;
            if (v != null) {
                for (Map.Entry<String, String> e : v.entrySet()) {
                    String[] key = e.getKey().split("/", 2);
                    if (key.length == 2) {
                        applyState(key[0], "null".equals(key[1]) ? null : key[1], e.getValue());
                    }
                }
            }
        } catch (JsonParseException e) {
            logger.debug("Stored description of {} is unreadable: {}", getThing().getUID(), e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Synchronisation (protocol section 10)
    // ------------------------------------------------------------------
    private void sync(WbSmarthomeClient c)
            throws IOException, WbSmarthomeClient.RpcException, InterruptedException, UnsupportedApiException {
        synchronized (syncLock) {
            syncing = true;
            buffered.clear();
        }
        try {
            WbDtos.DeviceInfo info = c.call("Device.GetInfo", null, WbDtos.DeviceInfo.class);
            if (info.api > API_VERSION) {
                throw new UnsupportedApiException(
                        "Device uses API version " + info.api + ", the binding supports " + API_VERSION);
            }
            WbDtos.EntitiesResult entities = c.call("Device.GetEntities", null, WbDtos.EntitiesResult.class);
            WbDtos.StatesResult states = c.call("Device.GetStates", null, WbDtos.StatesResult.class);

            updateProperties(info);
            updateChannels(Objects.requireNonNullElse(entities.entities, List.of()));
            values.clear();
            List<WbDtos.StateEntry> list = states.states;
            if (list != null) {
                for (WbDtos.StateEntry s : list) {
                    String value = s.value;
                    if (value != null) {
                        applyState(s.id, s.channel, value);
                    }
                }
            }
            lastSeenMs = System.currentTimeMillis();
        } finally {
            List<String[]> replay;
            synchronized (syncLock) {
                syncing = false;
                replay = new ArrayList<>(buffered);
                buffered.clear();
            }
            for (String[] n : replay) {
                applyState(n[0], n[1], Objects.requireNonNull(n[2]));
            }
        }
        save();
    }

    private void updateProperties(WbDtos.DeviceInfo info) {
        deviceId = info.id;
        sleepPeriod = info.sleep;
        entitiesHash = info.entities_hash;
        Map<String, String> props = new HashMap<>(editProperties());
        props.put(PROPERTY_ID, info.id);
        props.put(Thing.PROPERTY_MODEL_ID, info.model);
        props.put(Thing.PROPERTY_SERIAL_NUMBER, info.serial);
        props.put(Thing.PROPERTY_MAC_ADDRESS, info.mac);
        props.put(PROPERTY_API, String.valueOf(info.api));
        props.put(PROPERTY_SLEEP, String.valueOf(info.sleep));
        putIfNotNull(props, PROPERTY_ENTITIES_HASH, info.entities_hash);
        putIfNotNull(props, Thing.PROPERTY_VENDOR, info.manufacturer);
        putIfNotNull(props, Thing.PROPERTY_FIRMWARE_VERSION, info.sw_version);
        putIfNotNull(props, Thing.PROPERTY_HARDWARE_VERSION, info.hw_version);
        updateProperties(props);
    }

    private static void putIfNotNull(Map<String, String> map, String key, @Nullable String value) {
        if (value != null && !value.isEmpty()) {
            map.put(key, value);
        }
    }

    private void updateChannels(List<WbDtos.Entity> entities) {
        entityList = List.copyOf(entities);
        Map<String, Spec> newSpecs = new LinkedHashMap<>();
        Map<String, List<Spec>> byEntity = new HashMap<>();
        for (WbDtos.Entity e : entities) {
            for (Spec spec : ChannelMapper.map(e)) {
                newSpecs.put(spec.channelId(), spec);
                List<Spec> list = byEntity.get(spec.entityId());
                if (list == null) {
                    list = new ArrayList<>();
                    byEntity.put(spec.entityId(), list);
                }
                list.add(spec);
            }
        }

        List<Channel> channels = new ArrayList<>();
        for (Spec spec : newSpecs.values()) {
            ChannelUID uid = new ChannelUID(getThing().getUID(), spec.channelId());
            ChannelBuilder builder = ChannelBuilder
                    .create(uid, spec.kind() == Kind.TRIGGER ? null : spec.kind().itemType)
                    .withType(spec.kind().type).withLabel(spec.label())
                    .withKind(spec.kind() == Kind.TRIGGER ? ChannelKind.TRIGGER : ChannelKind.STATE);
            channels.add(builder.build());
            stateDescriptionProvider.set(uid, spec.description());
        }
        if (!sameChannels(getThing().getChannels(), channels)) {
            ThingBuilder builder = editThing();
            builder.withoutChannels(getThing().getChannels());
            builder.withChannels(channels);
            updateThing(builder.build());
        }
        specs = newSpecs;
        specsByEntity = byEntity;
    }

    private static boolean sameChannels(List<Channel> current, List<Channel> wanted) {
        if (current.size() != wanted.size()) {
            return false;
        }
        for (int i = 0; i < current.size(); i++) {
            Channel a = current.get(i);
            Channel b = wanted.get(i);
            if (!a.getUID().equals(b.getUID()) || !Objects.equals(a.getChannelTypeUID(), b.getChannelTypeUID())
                    || !Objects.equals(a.getLabel(), b.getLabel())) {
                return false;
            }
        }
        return true;
    }

    private void applyState(String entityId, @Nullable String wbChannel, String value) {
        values.put(entityId + "/" + wbChannel, value);
        List<Spec> list = specsByEntity.get(entityId);
        if (list == null) {
            return;
        }
        for (Spec spec : list) {
            boolean match = Objects.equals(spec.wbChannel(), wbChannel)
                    || (spec.kind() == Kind.ROLLERSHUTTER && "position".equals(wbChannel));
            if (match) {
                State state = ChannelMapper.toState(spec, wbChannel, value);
                if (state != null) {
                    updateState(spec.channelId(), state);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Notifications (connection thread: never block here)
    // ------------------------------------------------------------------
    @Override
    public void onState(String entityId, @Nullable String channel, String value) {
        lastSeenMs = System.currentTimeMillis();
        synchronized (syncLock) {
            if (syncing) {
                buffered.add(new String[] { entityId, channel, value });
                return;
            }
        }
        applyState(entityId, channel, value);
    }

    @Override
    public void onEvent(String entityId, String event, @Nullable String value) {
        Spec spec = specs.get(entityId);
        if (spec != null && spec.kind() == Kind.TRIGGER) {
            // events: the event type, triggers: "trigger", tags: the tag id
            triggerChannel(spec.channelId(), value != null ? value : event);
        }
    }

    @Override
    public void onDeviceChanged() {
        scheduler.execute(() -> {
            WbSmarthomeClient c = client;
            if (c == null) {
                return;
            }
            try {
                sync(c);
            } catch (IOException | WbSmarthomeClient.RpcException | UnsupportedApiException e) {
                logger.debug("Reloading {} failed: {}", config.host, e.getMessage());
                c.disconnect();
                updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, e.getMessage());
                scheduleReconnect();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    @Override
    public void onDisconnected(String reason) {
        if (sleeping()) {
            logger.debug("{} went to sleep", config.host);
            save();
            scheduleGraceCheck();
            return;
        }
        logger.debug("Connection to {} lost: {}", config.host, reason);
        updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, reason);
        scheduleReconnect();
    }

    // ------------------------------------------------------------------
    // Commands
    // ------------------------------------------------------------------
    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        Spec spec = specs.get(channelUID.getId());
        if (spec == null) {
            return;
        }
        if (command instanceof RefreshType) {
            String wbChannel = spec.kind() == Kind.ROLLERSHUTTER ? "position" : spec.wbChannel();
            String value = values.get(spec.entityId() + "/" + wbChannel);
            if (value == null && spec.kind() == Kind.ROLLERSHUTTER) {
                wbChannel = null;
                value = values.get(spec.entityId() + "/null");
            }
            if (value != null) {
                State state = ChannelMapper.toState(spec, wbChannel, value);
                if (state != null) {
                    updateState(channelUID, state);
                }
            }
            return;
        }
        Target target = ChannelMapper.toCommand(spec, command);
        WbSmarthomeClient c = client;
        if (target == null || c == null) {
            return;
        }
        if (sleeping() && !c.isConnected()) {
            synchronized (queued) {
                queued.put(spec.entityId() + "/" + target.wbChannel(),
                        new QueuedCommand(spec.entityId(), target.wbChannel(), target.value()));
            }
            logger.debug("{} sleeps, queued {} for {}", config.host, command, channelUID);
        } else {
            try {
                c.command(spec.entityId(), target.wbChannel(), target.value());
            } catch (WbSmarthomeClient.RpcException e) {
                logger.warn("{}: command {} rejected by the device: {}", channelUID, command, e.getMessage());
            } catch (IOException e) {
                logger.debug("{}: command {} failed: {}", channelUID, command, e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (spec.kind() == Kind.BUTTON) {
            updateState(channelUID, OnOffType.OFF);
        }
    }
}
