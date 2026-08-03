// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>
//
// Structure derived from the ATAK-CIV plugin template (TAK Product Center) and
// substantially rewritten for this project. See COPYRIGHT.md.

package com.atakmap.android.meshcore.plugin;

import android.content.Context;

import com.atak.plugins.impl.AbstractPlugin;
import com.atak.plugins.impl.PluginContextProvider;
import com.atakmap.android.meshcore.MeshCoreMapComponent;

import gov.tak.api.plugin.IServiceController;

/**
 * ATAK 5.x entry point ({@code gov.tak.api.plugin.IPlugin} via the SDK's
 * {@link AbstractPlugin}), declared in {@code assets/plugin.xml}. The transapps
 * scaffolding this replaced was removed from ATAK in 5.0; everything below this
 * class — MapComponent, DropDownReceiver, the bridge — is unchanged from the
 * 4.6 build.
 */
public class MeshCoreLifecycle extends AbstractPlugin {

    private final static String TAG = "MeshCoreLifecycle";

    public MeshCoreLifecycle(IServiceController serviceController) {
        super(serviceController,
                new MeshCoreTool(pluginContext(serviceController)),
                new MeshCoreMapComponent());
        PluginNativeLoader.init(pluginContext(serviceController));
    }

    private static Context pluginContext(IServiceController serviceController) {
        return serviceController.getService(PluginContextProvider.class)
                .getPluginContext();
    }
}
