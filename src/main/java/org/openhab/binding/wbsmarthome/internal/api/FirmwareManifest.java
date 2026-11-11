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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/**
 * Firmware manifest (protocol section 14.2) and the verified download of its image.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public record FirmwareManifest(String version, String url, String sha256, long size, @Nullable String project,
        @Nullable String model, @Nullable String releaseNotes, @Nullable String releaseUrl) {

    public static final int FORMAT = 1;
    public static final int MAX_SIZE = 16 * 1024 * 1024;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");
    private static final int ESP_IMAGE_MAGIC = 0xE9;

    /** Manifest, image or download invalid */
    public static class FirmwareException extends IOException {
        private static final long serialVersionUID = 1L;

        public FirmwareException(String message) {
            super(message);
        }
    }

    /** Parse a manifest; a relative {@code url} is resolved against {@code baseUrl}. */
    public static FirmwareManifest parse(String json, String baseUrl) throws FirmwareException {
        JsonObject o;
        try {
            JsonElement e = JsonParser.parseString(json);
            if (!e.isJsonObject()) {
                throw new FirmwareException("manifest is not a JSON object");
            }
            o = e.getAsJsonObject();
        } catch (JsonParseException e) {
            throw new FirmwareException("manifest is not JSON: " + e.getMessage());
        }
        JsonElement format = o.get("format");
        if (format == null || !format.isJsonPrimitive() || !format.getAsJsonPrimitive().isNumber()
                || format.getAsInt() != FORMAT) {
            throw new FirmwareException("unsupported manifest format");
        }
        String version = string(o, "version");
        String url = string(o, "url");
        String sha256 = string(o, "sha256");
        if (version == null) {
            throw new FirmwareException("manifest: version missing");
        }
        if (url == null) {
            throw new FirmwareException("manifest: url missing");
        }
        if (sha256 == null || !SHA256.matcher(sha256).matches()) {
            throw new FirmwareException("manifest: sha256 must be 64 hex digits");
        }
        long size = 0;
        JsonElement s = o.get("size");
        if (s != null && !s.isJsonNull()) {
            if (!s.isJsonPrimitive() || !s.getAsJsonPrimitive().isNumber() || s.getAsLong() <= 0
                    || s.getAsLong() > MAX_SIZE) {
                throw new FirmwareException("manifest: invalid size");
            }
            size = s.getAsLong();
        }
        String absolute;
        try {
            absolute = new URI(baseUrl).resolve(new URI(url)).toString();
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new FirmwareException("manifest: invalid url " + url);
        }
        if (!absolute.startsWith("http://") && !absolute.startsWith("https://")) {
            throw new FirmwareException("manifest: url must be http(s)");
        }
        return new FirmwareManifest(version, absolute, sha256.toLowerCase(Locale.ROOT), size, string(o, "project"),
                string(o, "model"), string(o, "release_notes"), string(o, "release_url"));
    }

    private static @Nullable String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
            return null;
        }
        String v = e.getAsString();
        return v.isEmpty() ? null : v;
    }

    /** The manifest is for a device of this model (no model in the manifest: any) */
    public boolean matches(@Nullable String deviceModel) {
        String m = model;
        return m == null || m.equals(deviceModel);
    }

    private static HttpRequest.Builder request(String url, @Nullable String header, Duration timeout)
            throws FirmwareException {
        HttpRequest.Builder b;
        try {
            b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout).GET();
        } catch (IllegalArgumentException e) {
            throw new FirmwareException("invalid url " + url);
        }
        if (header != null && !header.isBlank()) {
            int colon = header.indexOf(':');
            if (colon <= 0 || header.indexOf('\n') >= 0 || header.indexOf('\r') >= 0) {
                throw new FirmwareException("header must look like 'Name: value'");
            }
            try {
                b.header(header.substring(0, colon).trim(), header.substring(colon + 1).trim());
            } catch (IllegalArgumentException e) {
                throw new FirmwareException("header not allowed: " + e.getMessage());
            }
        }
        return b;
    }

    /** Download and check a manifest. {@code header}: optional "Name: value" (e.g. PRIVATE-TOKEN of GitLab). */
    public static FirmwareManifest fetch(HttpClient http, String url, @Nullable String header)
            throws IOException, InterruptedException {
        HttpResponse<String> resp = http.send(request(url, header, Duration.ofSeconds(20)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new FirmwareException("manifest: HTTP " + resp.statusCode());
        }
        return parse(resp.body(), resp.uri().toString());
    }

    /** Download the image and verify size, SHA-256 and the ESP image header. */
    public byte[] download(HttpClient http, @Nullable String header) throws IOException, InterruptedException {
        HttpResponse<InputStream> resp = http.send(request(url, header, Duration.ofMinutes(5)).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        long limit = size > 0 ? size : MAX_SIZE;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = resp.body()) {
            if (resp.statusCode() != 200) {
                throw new FirmwareException("firmware: HTTP " + resp.statusCode());
            }
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() + n > limit) {
                    throw new FirmwareException("firmware larger than announced");
                }
                out.write(buf, 0, n);
            }
        }
        byte[] image = out.toByteArray();
        if (size > 0 && image.length != size) {
            throw new FirmwareException("firmware has " + image.length + " bytes, the manifest says " + size);
        }
        if (!sha256(image).equals(sha256)) {
            throw new FirmwareException("firmware does not match the SHA-256 of the manifest");
        }
        if (image.length == 0 || (image[0] & 0xFF) != ESP_IMAGE_MAGIC) {
            throw new FirmwareException("not an ESP firmware image");
        }
        return image;
    }

    public static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
