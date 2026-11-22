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

import org.eclipse.jdt.annotation.NonNullByDefault;

/**
 * Configuration of a device thing.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
public class WbSmarthomeConfiguration {
    public String host = "";
    public int port = 80;
    public String token = "";
    /** created by the binding for sleeping devices, sent by the device in X-WB-Hub-Token */
    public String hubToken = "";
    /** openHAB API token, only needed if the "implicit user role" of openHAB is disabled */
    public String openhabToken = "";
    /** firmware manifest (protocol section 14.2), empty: no firmware updates */
    public String firmwareUrl = "";
    /** optional "Name: value" header for the download of manifest and image (e.g. PRIVATE-TOKEN of GitLab) */
    public String firmwareHeader = "";
    /** Displays (Tegulo): layout as JSON with an "item" per widget, empty: none */
    public String displayLayout = "";
}
