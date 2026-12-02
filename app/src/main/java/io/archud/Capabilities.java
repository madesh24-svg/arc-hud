package io.archud;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;

import java.util.ArrayList;
import java.util.List;

/**
 * What this TV can do, worked out by ARC itself from public Android facts, as a short comma-separated list that the
 * announcement and /state carry to every phone. Nothing here is typed in by anyone and nothing private is included.
 * Tokens: screenon (ARC offers the screen-on request), mac (the TV can tell phones its real hardware address, which
 * network wake needs), bridge (the TV looks off but stays reachable: ARC holds its CPU lock), remote (the Google TV
 * Remote Service is installed), secure (ARC holds WRITE_SECURE_SETTINGS), wifi or eth (how it is connected), cast
 * (Google Cast is present), adb (real keys authorised), a11y (ARC remote control switched on), sdkNN (Android version).
 */
final class Capabilities {
    private Capabilities() {
    }

    static String tokens(Context c) {
        List<String> t = new ArrayList<>();
        t.add("screenon");
        if (Announcer.real(Announcer.mac())) {
            t.add("mac");
        }
        if (LinkService.holding()) {
            t.add("bridge");
        }
        if (installed(c, "com.google.android.tv.remote.service")) {
            t.add("remote");
        }
        if (AdbKeeper.permitted(c)) {
            t.add("secure");
        }
        if (AdbKeeper.lowPowerStandbyOn(c)) {
            t.add("lps"); // Low Power Standby is on: ARC itself may be cut off while the TV sleeps
        }
        String link = link(c);
        if (!link.isEmpty()) {
            t.add(link);
        }
        if (installed(c, "com.google.android.apps.mediashell")) {
            t.add("cast");
        }
        if (AdbClient.authorized(c)) {
            t.add("adb");
        }
        if (ArcAccessibility.running()) {
            t.add("a11y");
        }
        t.add("sdk" + Build.VERSION.SDK_INT);
        StringBuilder sb = new StringBuilder();
        for (String s : t) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(s);
        }
        return sb.toString();
    }

    private static String link(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network n = cm == null ? null : cm.getActiveNetwork();
            NetworkCapabilities nc = n == null ? null : cm.getNetworkCapabilities(n);
            if (nc == null) {
                return "";
            }
            if (nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                return "eth";
            }
            if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return "wifi";
            }
        } catch (RuntimeException ignored) {
            // no connectivity information
        }
        return "";
    }

    private static boolean installed(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }
}
