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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.wbsmarthome.internal.ChannelMapper.Kind;
import org.openhab.binding.wbsmarthome.internal.ChannelMapper.Spec;
import org.openhab.binding.wbsmarthome.internal.ChannelMapper.Target;
import org.openhab.binding.wbsmarthome.internal.api.WbDtos;
import org.openhab.binding.wbsmarthome.internal.api.WbSmarthomeClient;
import org.openhab.core.library.types.OnOffType;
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

/**
 * Handler of one WB Smarthome device. The channels are created from the device's own description
 * (Device.GetEntities) and updated by its notifications.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public class WbSmarthomeHandler extends BaseThingHandler implements WbSmarthomeClient.Listener {

    private static final int[] RECONNECT_DELAYS_S = { 1, 2, 5, 10, 30, 60 };

    private final Logger logger = LoggerFactory.getLogger(WbSmarthomeHandler.class);
    private final WbSmarthomeStateDescriptionProvider stateDescriptionProvider;

    private WbSmarthomeConfiguration config = new WbSmarthomeConfiguration();
    private @Nullable WbSmarthomeClient client;
    private @Nullable ScheduledFuture<?> reconnectJob;
    private int reconnectAttempt;
    private volatile boolean disposed;

    /** channel id -> spec */
    private volatile Map<String, Spec> specs = Map.of();
    /** entity id -> specs of the entity */
    private volatile Map<String, List<Spec>> specsByEntity = Map.of();
    /** last values, key: entity id + "/" + channel */
    private final Map<String, String> values = new ConcurrentHashMap<>();

    private final Object syncLock = new Object();
    private boolean syncing;
    private final List<String[]> buffered = new ArrayList<>();

    public WbSmarthomeHandler(Thing thing, WbSmarthomeStateDescriptionProvider stateDescriptionProvider) {
        super(thing);
        this.stateDescriptionProvider = stateDescriptionProvider;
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
        updateStatus(ThingStatus.UNKNOWN);
        scheduler.execute(this::connect);
    }

    @Override
    public void dispose() {
        disposed = true;
        ScheduledFuture<?> job = reconnectJob;
        if (job != null) {
            job.cancel(true);
            reconnectJob = null;
        }
        WbSmarthomeClient c = client;
        client = null;
        if (c != null) {
            c.disconnect();
        }
        stateDescriptionProvider.removeThing(getThing().getUID());
        super.dispose();
    }

    private synchronized void connect() {
        if (disposed) {
            return;
        }
        WbSmarthomeClient old = client;
        if (old != null) {
            old.disconnect();
        }
        WbSmarthomeClient c = new WbSmarthomeClient(config.host, config.port, config.token, this, scheduler);
        client = c;
        try {
            c.connect();
            sync(c);
            reconnectAttempt = 0;
            updateStatus(ThingStatus.ONLINE);
        } catch (WbSmarthomeClient.AuthException e) {
            c.disconnect();
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR, "@text/offline.invalid-token");
        } catch (UnsupportedApiException e) {
            c.disconnect();
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR, e.getMessage());
        } catch (IOException | WbSmarthomeClient.RpcException e) {
            c.disconnect();
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, e.getMessage());
            scheduleReconnect();
        } catch (InterruptedException e) {
            c.disconnect();
            Thread.currentThread().interrupt();
        }
    }

    private void scheduleReconnect() {
        if (disposed) {
            return;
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
    }

    private void updateProperties(WbDtos.DeviceInfo info) {
        Map<String, String> props = new HashMap<>(editProperties());
        props.put(PROPERTY_ID, info.id);
        props.put(Thing.PROPERTY_MODEL_ID, info.model);
        props.put(Thing.PROPERTY_SERIAL_NUMBER, info.serial);
        props.put(Thing.PROPERTY_MAC_ADDRESS, info.mac);
        props.put(PROPERTY_API, String.valueOf(info.api));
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
    // Notifications (WebSocket thread: never block here)
    // ------------------------------------------------------------------
    @Override
    public void onState(String entityId, @Nullable String channel, String value) {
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
        try {
            c.command(spec.entityId(), target.wbChannel(), target.value());
        } catch (WbSmarthomeClient.RpcException e) {
            logger.warn("{}: command {} rejected by the device: {}", channelUID, command, e.getMessage());
        } catch (IOException e) {
            logger.debug("{}: command {} failed: {}", channelUID, command, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (spec.kind() == Kind.BUTTON) {
            updateState(channelUID, OnOffType.OFF);
        }
    }
}
