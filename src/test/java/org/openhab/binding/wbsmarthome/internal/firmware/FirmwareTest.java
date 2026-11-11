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

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openhab.binding.wbsmarthome.internal.WbSmarthomeBindingConstants;
import org.openhab.binding.wbsmarthome.internal.api.FirmwareManifest;
import org.openhab.binding.wbsmarthome.internal.api.FirmwareManifest.FirmwareException;
import org.openhab.core.thing.binding.firmware.Firmware;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Firmware manifest, verified download and the offers of the servlet (protocol section 14).
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public class FirmwareTest {

    private static final byte[] IMAGE = image();
    private static final String SHA = FirmwareManifest.sha256(IMAGE);

    private @NonNullByDefault({}) HttpServer server;
    private @NonNullByDefault({}) String base;

    private static byte[] image() {
        byte[] b = new byte[5000];
        Arrays.fill(b, (byte) 1);
        b[0] = (byte) 0xE9;
        return b;
    }

    @BeforeEach
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fw/manifest.json", ex -> {
            if (!"secret".equals(ex.getRequestHeaders().getFirst("PRIVATE-TOKEN"))) {
                send(ex, 401, new byte[0]);
                return;
            }
            String json = "{\"format\":1,\"project\":\"smarthome-battery\",\"model\":\"Battery\",\"version\":\"2.1.0\","
                    + "\"url\":\"fw.bin\",\"sha256\":\"" + SHA + "\",\"size\":" + IMAGE.length
                    + ",\"release_notes\":\"Faster\"}";
            send(ex, 200, json.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/fw/fw.bin", ex -> send(ex, 200, IMAGE));
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    public void stop() {
        server.stop(0);
    }

    private static void send(HttpExchange ex, int status, byte[] body) throws IOException {
        ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
        }
    }

    @Test
    public void parseResolvesRelativeUrlsAndValidates() throws FirmwareException {
        FirmwareManifest m = FirmwareManifest.parse(
                "{\"format\":1,\"version\":\"2.1.0\",\"url\":\"a/fw.bin\",\"sha256\":\"" + SHA.toUpperCase() + "\"}",
                "https://reg.example/pkg/latest/manifest.json");
        assertEquals("https://reg.example/pkg/latest/a/fw.bin", m.url());
        assertEquals(SHA, m.sha256());
        assertTrue(m.matches("anything"));

        String[] bad = { "[]", "{\"format\":2,\"version\":\"1\",\"url\":\"x\",\"sha256\":\"" + SHA + "\"}",
                "{\"format\":1,\"url\":\"x\",\"sha256\":\"" + SHA + "\"}",
                "{\"format\":1,\"version\":\"1\",\"url\":\"x\",\"sha256\":\"abc\"}",
                "{\"format\":1,\"version\":\"1\",\"url\":\"ftp://h/x\",\"sha256\":\"" + SHA + "\"}",
                "{\"format\":1,\"version\":\"1\",\"url\":\"x\",\"sha256\":\"" + SHA + "\",\"size\":-1}", "no json" };
        for (String json : bad) {
            assertThrows(FirmwareException.class, () -> FirmwareManifest.parse(json, "http://h/m.json"), json);
        }
    }

    @Test
    public void fetchAndDownloadWithHeader() throws IOException, InterruptedException {
        HttpClient http = HttpClient.newHttpClient();
        assertThrows(FirmwareException.class, () -> FirmwareManifest.fetch(http, base + "/fw/manifest.json", null));
        FirmwareManifest m = FirmwareManifest.fetch(http, base + "/fw/manifest.json", "PRIVATE-TOKEN: secret");
        assertEquals("2.1.0", m.version());
        assertEquals(base + "/fw/fw.bin", m.url());
        assertTrue(m.matches("Battery"));
        assertFalse(m.matches("Other"));
        assertArrayEquals(IMAGE, m.download(http, null));

        FirmwareManifest wrongHash = new FirmwareManifest("2.1.0", m.url(), "0".repeat(64), 0, null, null, null, null);
        assertThrows(FirmwareException.class, () -> wrongHash.download(http, null));
        FirmwareManifest tooSmall = new FirmwareManifest("2.1.0", m.url(), SHA, IMAGE.length - 1, null, null, null,
                null);
        assertThrows(FirmwareException.class, () -> tooSmall.download(http, null));
        assertThrows(FirmwareException.class, () -> FirmwareManifest.fetch(http, base + "/fw/manifest.json", "x"));
    }

    @Test
    public void firmwareForTheThingPage() throws FirmwareException {
        FirmwareManifest m = FirmwareManifest
                .parse("{\"format\":1,\"version\":\"2.1.0\",\"url\":\"fw.bin\",\"sha256\":\"" + SHA
                        + "\",\"size\":5000,\"model\":\"Battery\",\"release_notes\":\"Faster\"}", "http://h/m.json");
        Firmware f = WbSmarthomeFirmwareProvider.toFirmware(m);
        assertEquals(WbSmarthomeBindingConstants.THING_TYPE_DEVICE, f.getThingTypeUID());
        assertEquals("2.1.0", f.getVersion());
        assertEquals("Battery", f.getModel());
        assertTrue(f.isModelRestricted());
        assertEquals("Faster", f.getChangelog());
        assertEquals("http://h/fw.bin", f.getProperties().get(WbSmarthomeFirmwareProvider.PROP_URL));
        assertEquals(SHA, f.getProperties().get(WbSmarthomeFirmwareProvider.PROP_SHA256));
        assertEquals("5000", f.getProperties().get(WbSmarthomeFirmwareProvider.PROP_SIZE));
        assertTrue(f.isSuccessorVersion("2.0.0"));
    }

    @Test
    public void servletOffersExpire() {
        FirmwareServlet servlet = new FirmwareServlet();
        String expired = servlet.offer(IMAGE, -1);
        assertNull(servlet.get(expired));
        String token = servlet.offer(IMAGE, FirmwareServlet.TTL_MS);
        assertTrue(token.length() >= 40);
        assertArrayEquals(IMAGE, servlet.get(token));
        assertNull(servlet.get("guess"));
        servlet.withdraw(token);
        assertNull(servlet.get(token));
    }
}
