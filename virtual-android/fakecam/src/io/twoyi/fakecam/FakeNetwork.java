package io.twoyi.fakecam;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.SystemClock;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;

/**
 * The virtual phone shares the real phone's internet connection, but its
 * Android system has no network device to see, so it reports "not
 * connected" and apps that ask first (Google sign-in, Play Store) give up.
 * This registers a Wi-Fi network with the connectivity service whenever
 * there is no active network, the way a network driver's agent would.
 *
 * Everything is done through hidden Android 8.1 interfaces, by reflection.
 */
final class FakeNetwork {
    private static final int CMD_CHANNEL_FULL_CONNECTION = 0x11001;
    private static final int CMD_CHANNEL_FULLY_CONNECTED = 0x11002;
    private static final int CMD_CHANNEL_DISCONNECTED = 0x11004;
    private static final int TYPE_WIFI = 1;
    private static final int TRANSPORT_WIFI = 1;
    private static final int NET_CAPABILITY_INTERNET = 12;
    private static final int SCORE = 60;
    private static final long CHECK_INTERVAL_MS = 20_000;
    /** Lets a broken build be switched off from the host side without a new APK. */
    private static final java.io.File DISABLE_FILE = new java.io.File("/data/local/tmp/no-fake-network");

    private FakeNetwork() {
    }

    static void start() {
        HandlerThread channel = new HandlerThread("fake-network-channel");
        channel.start();
        // Answers the connectivity service's channel handshake.
        final Handler handler = new Handler(channel.getLooper()) {
            @Override
            public void handleMessage(Message msg) {
                if (msg.what == CMD_CHANNEL_FULL_CONNECTION) {
                    try {
                        Message reply = Message.obtain();
                        reply.what = CMD_CHANNEL_FULLY_CONNECTED;
                        reply.arg1 = 0; // success
                        reply.replyTo = new Messenger(this);
                        msg.replyTo.send(reply);
                        FLog.i("network channel connected");
                    } catch (Exception e) {
                        FLog.e("network channel handshake failed", e);
                    }
                } else if (msg.what == CMD_CHANNEL_DISCONNECTED) {
                    FLog.i("network channel disconnected");
                }
            }
        };

        Thread watcher = new Thread(() -> {
            // Validation needs to reach a test server through the fake
            // network, which may not be routable; accept it unvalidated.
            run("settings", "put", "global", "captive_portal_mode", "0");
            while (true) {
                SystemClock.sleep(CHECK_INTERVAL_MS);
                try {
                    if (DISABLE_FILE.exists()) {
                        continue;
                    }
                    Object service = connectivity();
                    if (service == null) {
                        continue;
                    }
                    Object active = service.getClass().getMethod("getActiveNetworkInfo").invoke(service);
                    if (active == null) {
                        register(service, new Messenger(handler));
                    }
                } catch (Throwable e) {
                    FLog.e("network check failed", e);
                }
            }
        }, "fake-network");
        watcher.setDaemon(true);
        watcher.start();
    }

    private static void run(String... command) {
        try {
            new ProcessBuilder(command).redirectErrorStream(true).start().waitFor();
        } catch (Throwable e) {
            FLog.e("command failed: " + command[0], e);
        }
    }

    private static Object connectivity() throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "connectivity");
        if (binder == null) {
            return null;
        }
        return Class.forName("android.net.IConnectivityManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    private static void register(Object service, Messenger messenger) throws Exception {
        Class<?> infoClass = Class.forName("android.net.NetworkInfo");
        Constructor<?> infoCtor = infoClass.getConstructor(int.class, int.class, String.class, String.class);
        Object info = infoCtor.newInstance(TYPE_WIFI, 0, "WIFI", "");
        infoClass.getMethod("setIsAvailable", boolean.class).invoke(info, true);
        infoClass.getMethod("setDetailedState", android.net.NetworkInfo.DetailedState.class,
                String.class, String.class)
                .invoke(info, android.net.NetworkInfo.DetailedState.CONNECTED, null, "\"PocketDroid\"");

        Class<?> capsClass = Class.forName("android.net.NetworkCapabilities");
        Object caps = capsClass.getConstructor().newInstance();
        // The default constructor already includes NOT_RESTRICTED, TRUSTED and NOT_VPN.
        capsClass.getMethod("addTransportType", int.class).invoke(caps, TRANSPORT_WIFI);
        capsClass.getMethod("addCapability", int.class).invoke(caps, NET_CAPABILITY_INTERNET);
        capsClass.getMethod("setLinkUpstreamBandwidthKbps", int.class).invoke(caps, 20_000);
        capsClass.getMethod("setLinkDownstreamBandwidthKbps", int.class).invoke(caps, 50_000);

        // No interface name: there is no device for the system to configure.
        Class<?> linkClass = Class.forName("android.net.LinkProperties");
        Object link = linkClass.getConstructor().newInstance();
        Method addDns = linkClass.getMethod("addDnsServer", InetAddress.class);
        addDns.invoke(link, InetAddress.getByAddress(new byte[]{8, 8, 8, 8}));
        addDns.invoke(link, InetAddress.getByAddress(new byte[]{1, 1, 1, 1}));

        Class<?> miscClass = Class.forName("android.net.NetworkMisc");
        Object misc = miscClass.getConstructor().newInstance();
        miscClass.getField("explicitlySelected").setBoolean(misc, true);
        miscClass.getField("acceptUnvalidated").setBoolean(misc, true);

        Method register = service.getClass().getMethod("registerNetworkAgent", Messenger.class,
                infoClass, linkClass, capsClass, int.class, miscClass);
        Object netId = register.invoke(service, messenger, info, link, caps, SCORE, misc);
        FLog.i("registered fake Wi-Fi network, id " + netId);
    }
}
