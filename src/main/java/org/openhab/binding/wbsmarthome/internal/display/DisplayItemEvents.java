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

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.openhab.core.events.Event;
import org.openhab.core.events.EventSubscriber;
import org.openhab.core.items.events.ItemStateChangedEvent;
import org.osgi.service.component.annotations.Component;

/**
 * Passes state changes of items to the displays that show them.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
@Component(service = { EventSubscriber.class, DisplayItemEvents.class })
public class DisplayItemEvents implements EventSubscriber {

    private final Set<DisplaySync> displays = new CopyOnWriteArraySet<>();

    public void register(DisplaySync display) {
        displays.add(display);
    }

    public void unregister(DisplaySync display) {
        displays.remove(display);
    }

    @Override
    public Set<String> getSubscribedEventTypes() {
        return Set.of(ItemStateChangedEvent.TYPE);
    }

    @Override
    public void receive(Event event) {
        if (event instanceof ItemStateChangedEvent changed) {
            String item = changed.getItemName();
            for (DisplaySync display : displays) {
                if (display.items().contains(item)) {
                    display.itemChanged(item);
                }
            }
        }
    }
}
