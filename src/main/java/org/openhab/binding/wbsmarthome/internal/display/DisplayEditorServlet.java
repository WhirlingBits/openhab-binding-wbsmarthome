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
package org.openhab.binding.wbsmarthome.internal.display;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

import javax.servlet.Servlet;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.osgi.service.component.annotations.Component;

/**
 * The page of the layout editor ({@code http://<openhab>:8080/wbsmarthome/display-editor/}): static files only. The
 * page signs in at openHAB (or takes an API token) and uses the REST API of {@link DisplayEditorResource}, which only
 * administrators may call.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
@Component(service = Servlet.class, property = {
        "osgi.http.whiteboard.servlet.pattern=" + DisplayEditorServlet.PATH + "/*",
        "osgi.http.whiteboard.servlet.name=wbsmarthome-display-editor" })
public class DisplayEditorServlet extends HttpServlet {

    public static final String PATH = "/wbsmarthome/display-editor";
    private static final long serialVersionUID = 1L;
    /** The files of the page: name -> content type */
    private static final Map<String, String> FILES = Map.of("index.html", "text/html; charset=utf-8", "app.js",
            "text/javascript; charset=utf-8", "wb-display-editor.js", "text/javascript; charset=utf-8");

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String path = req.getPathInfo();
        if (path == null) {
            resp.sendRedirect(PATH + "/"); // relative files of the page need the slash
            return;
        }
        String name = "/".equals(path) ? "index.html" : path.substring(1);
        String type = FILES.get(name);
        if (type == null) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        try (InputStream in = DisplayEditorServlet.class.getResourceAsStream("/web/" + name)) {
            if (in == null) {
                resp.sendError(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            resp.setContentType(type);
            resp.setHeader("Cache-Control", "no-cache");
            resp.setHeader("X-Content-Type-Options", "nosniff");
            resp.setHeader("Referrer-Policy", "no-referrer"); // the sign-in code is in the URL for a moment
            resp.setHeader("Content-Security-Policy",
                    "default-src 'self'; style-src 'self' 'unsafe-inline'; frame-ancestors 'self'");
            in.transferTo(resp.getOutputStream());
        }
    }
}
