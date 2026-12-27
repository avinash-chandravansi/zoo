package io.twoyi.fixedlocation;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Backup start path in case the persistent-app start did not happen. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        App.start(context);
    }
}
