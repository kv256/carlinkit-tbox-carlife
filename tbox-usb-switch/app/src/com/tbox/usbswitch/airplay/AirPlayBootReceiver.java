package com.tbox.usbswitch.airplay;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Starts AirPlayService automatically on boot when persist.tbox.carlife.airplay=1.
 */
public final class AirPlayBootReceiver extends BroadcastReceiver {
    private static final String TAG = "TboxAirPlayBoot";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
            if (AirPlayService.isPropEnabled()) {
                try {
                    context.getPackageManager().getPackageInfo("com.tbox.airplay", 0);
                    Log.i(TAG, "Standalone com.tbox.airplay installed -> skipping legacy AirPlay 1");
                    return;
                } catch (Throwable ignored) {}
                Log.i(TAG, "persist.tbox.carlife.airplay=1 -> starting AirPlayService");
                AirPlayService.startService(context);
            }
        }
    }
}
