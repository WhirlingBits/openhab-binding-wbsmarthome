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

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.servlet.Servlet;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.osgi.service.component.annotations.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Serves verified firmware images to the devices ({@code http://<openhab>:8080/wbsmarthome/firmware/<token>}),
 * which download them with Sys.Update (protocol section 14). No login: the token in the URL, created for one
 * update and valid for a limited time, is the authorisation. Devices therefore never need credentials of the
 * registry.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
@Component(service = { Servlet.class, FirmwareServlet.class }, property = {
        "osgi.http.whiteboard.servlet.pattern=" + FirmwareServlet.PATH + "/*",
        "osgi.http.whiteboard.servlet.name=wbsmarthome-firmware" })
public class FirmwareServlet extends HttpServlet {

    public static final String PATH = "/wbsmarthome/firmware";
    /** sleeping devices fetch the image at a later wake-up */
    public static final long TTL_MS = 7L * 24 * 3600 * 1000;

    private static final long serialVersionUID = 1L;
    private final transient Logger logger = LoggerFactory.getLogger(FirmwareServlet.class);
    private final transient SecureRandom random = new SecureRandom();

    private record Offer(byte[] image, long expires) {
    }

    private final transient Map<String, Offer> offers = new ConcurrentHashMap<>();

    /** Serve {@code image} for {@code ttlMs}; returns the token of the URL. */
    public String offer(byte[] image, long ttlMs) {
        expire();
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        offers.put(token, new Offer(image, System.currentTimeMillis() + ttlMs));
        return token;
    }

    public void withdraw(@Nullable String token) {
        if (token != null) {
            offers.remove(token);
        }
    }

    public byte @Nullable [] get(String token) {
        expire();
        Offer o = offers.get(token);
        return o != null ? o.image() : null;
    }

    private void expire() {
        long now = System.currentTimeMillis();
        offers.values().removeIf(o -> o.expires() < now);
    }

    @Override
    protected void doGet(@Nullable HttpServletRequest req, @Nullable HttpServletResponse resp) throws IOException {
        if (req == null || resp == null) {
            return;
        }
        String path = req.getPathInfo();
        byte[] image = path != null && path.length() > 1 ? get(path.substring(1)) : null;
        if (image == null) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        logger.debug("Firmware download by {} ({} bytes)", req.getRemoteAddr(), image.length);
        resp.setContentType("application/octet-stream");
        resp.setHeader("Cache-Control", "no-store");
        resp.setContentLength(image.length);
        resp.getOutputStream().write(image);
    }
}
