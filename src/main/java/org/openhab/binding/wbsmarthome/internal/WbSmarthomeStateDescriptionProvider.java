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

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.type.DynamicStateDescriptionProvider;
import org.openhab.core.types.StateDescription;
import org.openhab.core.types.StateDescriptionFragment;
import org.openhab.core.types.StateDescriptionFragmentBuilder;
import org.openhab.core.types.StateOption;
import org.osgi.service.component.annotations.Component;

/**
 * Options, ranges and patterns of the dynamic channels, as described by the device.
 *
 * @author Whirlingbits - Initial contribution
 */
@NonNullByDefault
@Component(service = { DynamicStateDescriptionProvider.class, WbSmarthomeStateDescriptionProvider.class })
public class WbSmarthomeStateDescriptionProvider implements DynamicStateDescriptionProvider {

    private final Map<ChannelUID, StateDescriptionFragment> fragments = new ConcurrentHashMap<>();

    public void set(ChannelUID uid, @Nullable StateDescriptionFragment fragment) {
        if (fragment == null) {
            fragments.remove(uid);
        } else {
            fragments.put(uid, fragment);
        }
    }

    public void removeThing(ThingUID thingUID) {
        fragments.keySet().removeIf(uid -> uid.getThingUID().equals(thingUID));
    }

    @Override
    public @Nullable StateDescription getStateDescription(Channel channel, @Nullable StateDescription original,
            @Nullable Locale locale) {
        StateDescriptionFragment fragment = fragments.get(channel.getUID());
        if (fragment == null) {
            return null;
        }
        if (original == null) {
            return fragment.toStateDescription();
        }
        // Device values win, everything else comes from the channel type
        StateDescriptionFragmentBuilder b = StateDescriptionFragmentBuilder.create(original);
        BigDecimal min = fragment.getMinimum();
        BigDecimal max = fragment.getMaximum();
        BigDecimal step = fragment.getStep();
        String pattern = fragment.getPattern();
        List<StateOption> options = fragment.getOptions();
        Boolean readOnly = fragment.isReadOnly();
        if (min != null) {
            b.withMinimum(min);
        }
        if (max != null) {
            b.withMaximum(max);
        }
        if (step != null) {
            b.withStep(step);
        }
        if (pattern != null) {
            b.withPattern(pattern);
        }
        if (options != null && !options.isEmpty()) {
            b.withOptions(options);
        }
        if (readOnly != null) {
            b.withReadOnly(readOnly);
        }
        return b.build().toStateDescription();
    }
}
