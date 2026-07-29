
package com.atakmap.android.meshcore.plugin;

import android.content.Context;

import com.atak.plugins.impl.AbstractPluginTool;
import com.atakmap.android.meshcore.MeshCoreDropDownReceiver;

import gov.tak.api.util.Disposable;

/**
 * Toolbar entry: fires {@link MeshCoreDropDownReceiver#SHOW_PLUGIN} to open the
 * pane. Extends the 5.x SDK's {@link AbstractPluginTool} (the 4.6 build used a
 * vendored transapps copy, deleted with the port).
 */
public class MeshCoreTool extends AbstractPluginTool implements Disposable {

    public MeshCoreTool(Context context) {
        super(context,
                context.getString(R.string.app_name),
                context.getString(R.string.app_name),
                context.getResources().getDrawable(R.drawable.ic_meshcore_tool),
                MeshCoreDropDownReceiver.SHOW_PLUGIN);
    }

    @Override
    public void dispose() {
    }
}
