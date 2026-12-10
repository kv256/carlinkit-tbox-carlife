package com.tbox.airplay;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Auto-starts AirPlay2Service at boot when enabled in app preferences. */
public final class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "TboxAirPlay2Boot";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (AirPlay2Service.isAutoStartEnabled(context)) {
            Log.i(TAG, "Boot auto-start enabled -> starting AirPlay2Service");
            AirPlay2Service.startService(context);
        }
    }
}
