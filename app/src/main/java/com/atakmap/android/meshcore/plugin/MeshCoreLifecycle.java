
package com.atakmap.android.meshcore.plugin;


import com.atak.plugins.impl.AbstractPluginLifecycle;
import com.atakmap.android.meshcore.MeshCoreMapComponent;
import android.content.Context;


/**
 * Please note:
 *     Support for versions prior to 4.5.1 can make use of a copy of AbstractPluginLifeCycle shipped with
 *     the plugin.
 */
public class MeshCoreLifecycle extends AbstractPluginLifecycle {

    private final static String TAG = "MeshCoreLifecycle";

    public MeshCoreLifecycle(Context ctx) {
        super(ctx, new MeshCoreMapComponent());
        PluginNativeLoader.init(ctx);
    }

}
