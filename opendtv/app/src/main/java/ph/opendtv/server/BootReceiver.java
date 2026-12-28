package ph.opendtv.server;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restarts the LAN tuner service after boot when autostart is enabled. */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        if (!context.getSharedPreferences("opendtv_setup", Context.MODE_PRIVATE)
                .getBoolean("autostart", true)) return;
        HeadlessServerService.start(context);
    }
}
