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
package org.openhab.binding.wbsmarthome.internal.firmware;

import static org.openhab.binding.wbsmarthome.internal.WbSmarthomeBindingConstants.*;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.wbsmarthome.internal.api.FirmwareManifest;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.binding.firmware.Firmware;
import org.openhab.core.thing.binding.firmware.FirmwareBuilder;
import org.openhab.core.thing.firmware.FirmwareProvider;
import org.osgi.service.component.annotations.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Firmware of WB Smarthome devices from the manifest in the thing configuration ({@code firmwareUrl}, protocol
 * section 14.2). openHAB shows newer versions on the thing page and installs them with the handler
 * ({@link org.openhab.core.thing.binding.firmware.FirmwareUpdateHandler}).
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
@Component(service = FirmwareProvider.class)
public class WbSmarthomeFirmwareProvider implements FirmwareProvider {

    public static final String PROP_URL = "url";
    public static final String PROP_SHA256 = "sha256";
    public static final String PROP_SIZE = "size";
    private static final long CACHE_MS = 15 * 60 * 1000;

    private final Logger logger = LoggerFactory.getLogger(WbSmarthomeFirmwareProvider.class);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL).build();

    private record Cached(FirmwareManifest manifest, long time) {
    }

    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    @Override
    public @Nullable Firmware getFirmware(Thing thing, String version) {
        return getFirmware(thing, version, null);
    }

    @Override
    public @Nullable Firmware getFirmware(Thing thing, String version, @Nullable Locale locale) {
        Set<Firmware> all = getFirmwares(thing, locale);
        return all == null ? null : all.stream().filter(f -> f.getVersion().equals(version)).findFirst().orElse(null);
    }

    @Override
    public @Nullable Set<Firmware> getFirmwares(Thing thing) {
        return getFirmwares(thing, null);
    }

    @Override
    public @Nullable Set<Firmware> getFirmwares(Thing thing, @Nullable Locale locale) {
        if (!THING_TYPE_DEVICE.equals(thing.getThingTypeUID())) {
            return null;
        }
        Object url = thing.getConfiguration().get(CONFIG_FIRMWARE_URL);
        if (!(url instanceof String manifestUrl) || manifestUrl.isBlank()) {
            return Set.of();
        }
        Object header = thing.getConfiguration().get(CONFIG_FIRMWARE_HEADER);
        FirmwareManifest m = manifest(manifestUrl.trim(), header instanceof String h ? h : null);
        return m == null ? Set.of() : Set.of(toFirmware(m));
    }

    /** Invalidate the cache (e.g. before an installation) */
    public void refresh() {
        cache.clear();
    }

    private @Nullable FirmwareManifest manifest(String url, @Nullable String header) {
        String key = url + "\n" + (header != null ? header : "");
        Cached c = cache.get(key);
        if (c != null && System.currentTimeMillis() - c.time() < CACHE_MS) {
            return c.manifest();
        }
        try {
            FirmwareManifest m = FirmwareManifest.fetch(http, url, header);
            cache.put(key, new Cached(m, System.currentTimeMillis()));
            return m;
        } catch (IOException e) {
            logger.warn("Firmware manifest {}: {}", url, e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    static Firmware toFirmware(FirmwareManifest m) {
        Map<String, String> props = new HashMap<>();
        props.put(PROP_URL, m.url());
        props.put(PROP_SHA256, m.sha256());
        if (m.size() > 0) {
            props.put(PROP_SIZE, String.valueOf(m.size()));
        }
        FirmwareBuilder b = FirmwareBuilder.create(THING_TYPE_DEVICE, m.version()).withVendor("Whirlingbits")
                .withProperties(props);
        String model = m.model();
        if (model != null) {
            // only offered to things whose modelId property is this model
            b.withModel(model).withModelRestricted(true);
        }
        String project = m.project();
        if (project != null) {
            b.withDescription(project);
        }
        String notes = m.releaseNotes();
        if (notes != null) {
            b.withChangelog(notes);
        }
        String release = m.releaseUrl();
        if (release != null) {
            try {
                b.withOnlineChangelog(URI.create(release).toURL());
            } catch (MalformedURLException | IllegalArgumentException e) {
                // not a usable link: leave it out
            }
        }
        return b.build();
    }
}
