package io.twoyi.fixedlocation;

import android.app.AppOpsManager;
import android.app.Application;
import android.content.Context;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

/**
 * Feeds one fixed position to the system as both the GPS and the network
 * location, using Android's test-provider (mock location) API.
 */
public class App extends Application {
    private static final String TAG = "FixedLocation";

    // Kanpur Airport (KNU), Chakeri.
    static final double LATITUDE = 26.4043;
    static final double LONGITUDE = 80.4101;
    static final double ALTITUDE_M = 125;

    private static final String[] PROVIDERS = {
            LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER};

    private static boolean started;

    @Override
    public void onCreate() {
        super.onCreate();
        start(this);
    }

    static synchronized void start(Context context) {
        if (started) return;
        started = true;
        final Context app = context.getApplicationContext();
        Thread thread = new Thread(() -> run(app), "fixed-location");
        thread.setDaemon(true);
        thread.start();
    }

    private static void run(Context context) {
        boolean ready = false;
        while (true) {
            try {
                if (!ready) {
                    setUp(context);
                    ready = true;
                    Log.i(TAG, "feeding " + LATITUDE + "," + LONGITUDE);
                }
                push(context);
            } catch (Throwable e) {
                // The location service may not be up yet, or a provider was
                // removed; set everything up again on the next round.
                ready = false;
                Log.w(TAG, "will retry", e);
            }
            SystemClock.sleep(1000);
        }
    }

    private static void setUp(Context context) throws Exception {
        allowMockLocation(context);
        Settings.Secure.putInt(context.getContentResolver(),
                Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_HIGH_ACCURACY);

        LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        for (String provider : PROVIDERS) {
            try {
                lm.removeTestProvider(provider);
            } catch (Exception ignored) {
                // no test provider registered yet
            }
            lm.addTestProvider(provider, false, false, false, false,
                    true, true, true, Criteria.POWER_LOW, Criteria.ACCURACY_FINE);
            lm.setTestProviderEnabled(provider, true);
        }
    }

    /** Same effect as picking this app under "Select mock location app". */
    private static void allowMockLocation(Context context) throws Exception {
        AppOpsManager ops = (AppOpsManager) context.getSystemService(Context.APP_OPS_SERVICE);
        int op = AppOpsManager.class.getField("OP_MOCK_LOCATION").getInt(null);
        AppOpsManager.class
                .getMethod("setMode", int.class, int.class, String.class, int.class)
                .invoke(ops, op, android.os.Process.myUid(), context.getPackageName(),
                        AppOpsManager.MODE_ALLOWED);
    }

    private static void push(Context context) {
        LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        for (String provider : PROVIDERS) {
            Location location = new Location(provider);
            location.setLatitude(LATITUDE);
            location.setLongitude(LONGITUDE);
            location.setAltitude(ALTITUDE_M);
            location.setAccuracy(5f);
            location.setSpeed(0f);
            location.setBearing(0f);
            location.setTime(System.currentTimeMillis());
            location.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
            lm.setTestProviderLocation(provider, location);
        }
    }
}
