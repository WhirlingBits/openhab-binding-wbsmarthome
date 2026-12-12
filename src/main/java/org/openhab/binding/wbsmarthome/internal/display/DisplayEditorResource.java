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

import static org.openhab.binding.wbsmarthome.internal.WbSmarthomeBindingConstants.THING_TYPE_DEVICE;

import javax.annotation.security.RolesAllowed;
import javax.ws.rs.Consumes;
import javax.ws.rs.GET;
import javax.ws.rs.PUT;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.SecurityContext;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.wbsmarthome.internal.WbSmarthomeHandler;
import org.openhab.binding.wbsmarthome.internal.api.WbSmarthomeClient.RpcException;
import org.openhab.core.auth.Role;
import org.openhab.core.io.rest.RESTConstants;
import org.openhab.core.io.rest.RESTResource;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingRegistry;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingUID;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.jaxrs.whiteboard.JaxrsWhiteboardConstants;
import org.osgi.service.jaxrs.whiteboard.propertytypes.JaxrsApplicationSelect;
import org.osgi.service.jaxrs.whiteboard.propertytypes.JaxrsName;
import org.osgi.service.jaxrs.whiteboard.propertytypes.JaxrsResource;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/**
 * REST API of the layout editor (administrators only), used by the page of {@link DisplayEditorServlet}:
 *
 * <pre>
 * GET /rest/wbsmarthome/displays                 the things that are displays
 * GET /rest/wbsmarthome/displays/{thingUID}      layout on the device, its version, limits and widget catalog
 * PUT /rest/wbsmarthome/displays/{thingUID}      {"layout": ..., "version": n} store an edited layout
 * </pre>
 *
 * Errors are {@code {"code": ..., "message": ...}}: not_display (404), invalid_layout (400), layout_changed (409:
 * another system changed the layout since it was read), device_error (502).
 *
 * @author Whirlingbits - Initial contribution
 */
@Component(service = { RESTResource.class, DisplayEditorResource.class })
@JaxrsResource
@JaxrsName(DisplayEditorResource.PATH)
@JaxrsApplicationSelect("(" + JaxrsWhiteboardConstants.JAX_RS_NAME + "=" + RESTConstants.JAX_RS_NAME + ")")
@Path(DisplayEditorResource.PATH)
@RolesAllowed({ Role.ADMIN })
@NonNullByDefault
public class DisplayEditorResource implements RESTResource {

    public static final String PATH = "wbsmarthome";

    private final ThingRegistry thingRegistry;

    @Activate
    public DisplayEditorResource(@Reference ThingRegistry thingRegistry) {
        this.thingRegistry = thingRegistry;
    }

    private static @Nullable DisplaySync sync(@Nullable Thing thing) {
        if (thing == null || !THING_TYPE_DEVICE.equals(thing.getThingTypeUID())) {
            return null;
        }
        DisplaySync sync = thing.getHandler() instanceof WbSmarthomeHandler handler ? handler.getDisplaySync() : null;
        return sync != null && sync.isDisplay() ? sync : null;
    }

    @GET
    @Path("/displays")
    @Produces(MediaType.APPLICATION_JSON)
    public Response displays(@Context SecurityContext security) {
        if (!isAdmin(security)) {
            return forbidden();
        }
        JsonArray list = new JsonArray();
        for (Thing thing : thingRegistry.getAll()) {
            if (sync(thing) == null) {
                continue;
            }
            JsonObject entry = new JsonObject();
            entry.addProperty("uid", thing.getUID().getAsString());
            String label = thing.getLabel();
            entry.addProperty("label", label != null ? label : thing.getUID().getId());
            entry.addProperty("online", thing.getStatus() == ThingStatus.ONLINE);
            list.add(entry);
        }
        JsonObject result = new JsonObject();
        result.add("displays", list);
        return json(Response.Status.OK, result);
    }

    private @Nullable DisplaySync find(String thingUID) {
        try {
            return sync(thingRegistry.get(new ThingUID(thingUID)));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @GET
    @Path("/displays/{thingUID}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response get(@Context SecurityContext security, @PathParam("thingUID") String thingUID) {
        if (!isAdmin(security)) {
            return forbidden();
        }
        DisplaySync sync = find(thingUID);
        if (sync == null) {
            return error(Response.Status.NOT_FOUND, "not_display", "Not a display, or not connected yet");
        }
        try {
            return json(Response.Status.OK, sync.editorData());
        } catch (IllegalStateException e) {
            return error(Response.Status.NOT_FOUND, "not_display", e.getMessage());
        }
    }

    @PUT
    @Path("/displays/{thingUID}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response save(@Context SecurityContext security, @PathParam("thingUID") String thingUID, String body) {
        if (!isAdmin(security)) {
            return forbidden();
        }
        DisplaySync sync = find(thingUID);
        if (sync == null) {
            return error(Response.Status.NOT_FOUND, "not_display", "Not a display");
        }
        JsonObject layout;
        Long version = null;
        try {
            JsonElement json = JsonParser.parseString(body);
            JsonElement l = json.isJsonObject() ? json.getAsJsonObject().get("layout") : null;
            if (l == null || !l.isJsonObject()) {
                return error(Response.Status.BAD_REQUEST, "invalid_layout", "No layout");
            }
            layout = l.getAsJsonObject();
            JsonElement v = json.getAsJsonObject().get("version");
            if (v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) {
                version = v.getAsLong();
            }
        } catch (JsonParseException | IllegalStateException e) {
            return error(Response.Status.BAD_REQUEST, "invalid_layout", "Not valid JSON");
        }
        try {
            JsonObject stored = sync.writeEdited(layout, version);
            JsonObject result = new JsonObject();
            JsonObject withoutVersion = stored.deepCopy();
            JsonElement v = withoutVersion.remove("version");
            result.add("layout", withoutVersion);
            result.add("version", v);
            return json(Response.Status.OK, result);
        } catch (DisplaySync.LayoutChangedException e) {
            return error(Response.Status.CONFLICT, "layout_changed", e.getMessage());
        } catch (DisplaySync.InvalidLayoutException e) {
            return error(Response.Status.BAD_REQUEST, "invalid_layout", e.getMessage());
        } catch (RpcException e) {
            // rejected by the device (its rules: grid, ids, limits)
            return error(Response.Status.BAD_REQUEST, "invalid_layout", e.getMessage());
        } catch (Exception e) {
            return error(Response.Status.BAD_GATEWAY, "device_error", e.getMessage());
        }
    }

    /**
     * Besides {@code @RolesAllowed}: the add-on parent imports its package optionally, without it the annotation would
     * not be seen.
     */
    private static boolean isAdmin(@Nullable SecurityContext security) {
        return security != null && security.isUserInRole(Role.ADMIN);
    }

    private static Response forbidden() {
        return error(Response.Status.FORBIDDEN, "forbidden", "Administrators only");
    }

    private static Response json(Response.Status status, JsonObject body) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(body.toString()).build();
    }

    private static Response error(Response.Status status, String code, @Nullable String message) {
        JsonObject body = new JsonObject();
        body.addProperty("code", code);
        body.addProperty("message", message != null ? message : code);
        return json(status, body);
    }
}
