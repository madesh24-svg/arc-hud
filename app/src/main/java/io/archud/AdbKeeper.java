package io.archud;

import android.content.Context;
import android.content.pm.PackageManager;
import android.provider.Settings;

/**
 * Gives the TV back the wireless debugging switch a power cut resets, but only if the user had it on before. It never
 * turns wireless debugging on for a TV where it was not on, and it needs the one permission WRITE_SECURE_SETTINGS
 * (granted once through adb); without that permission it does nothing.
 */
final class AdbKeeper {
    private static final String KEY = "adb_wifi_enabled";
    private static final String WAS_ON = "adb_wifi_was_on";
    /** True once this run of the app has seen the switch on, so a later "off" means the user turned it off. */
    private static volatile boolean sawOn;

    private AdbKeeper() {
    }

    /** Called while ARC runs: remembers that wireless debugging was on, or that the user switched it off. */
    static void remember(Context c) {
        try {
            int on = Settings.Global.getInt(c.getContentResolver(), KEY, 0);
            if (on == 1) {
                sawOn = true;
                Prefs.get(c).edit().putBoolean(WAS_ON, true).apply();
            } else if (sawOn) {
                sawOn = false;
                Prefs.get(c).edit().putBoolean(WAS_ON, false).apply();
            }
        } catch (RuntimeException ignored) {
            // the setting is not readable on this TV
        }
    }

    /** Called at boot: switches wireless debugging back on if it was on before the power cut. */
    static void restore(Context c) {
        if (!Prefs.get(c).getBoolean(WAS_ON, false)) {
            return;
        }
        if (c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            if (Settings.Global.getInt(c.getContentResolver(), KEY, 0) != 1) {
                Settings.Global.putInt(c.getContentResolver(), KEY, 1);
            }
        } catch (RuntimeException ignored) {
            // the TV did not accept the change; nothing else to do
        }
    }

    private static final String LPS = "low_power_standby_enabled";
    private static final String LPS_WAS_ON = "lps_was_on";

    /** True while Android's Low Power Standby is on: it cuts the network of apps like ARC while the TV is asleep. */
    static boolean lowPowerStandbyOn(Context c) {
        try {
            return Settings.Global.getInt(c.getContentResolver(), LPS, 0) == 1;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Android 14 TVs cut the network and the wake locks of apps that are not on a short exemption list while the TV
     * sleeps, so a phone could not reach ARC to turn the TV on. While ARC LINK is on, ARC switches that feature off
     * (it needs WRITE_SECURE_SETTINGS) and remembers that it did; releaseReachable puts the user's setting back.
     */
    static void keepReachable(Context c) {
        if (!permitted(c) || !lowPowerStandbyOn(c)) {
            return;
        }
        try {
            Prefs.get(c).edit().putBoolean(LPS_WAS_ON, true).apply();
            Settings.Global.putInt(c.getContentResolver(), LPS, 0);
        } catch (RuntimeException ignored) {
            // the TV did not accept the change; ARC stays reachable only while the TV is awake
        }
    }

    /** Gives back Low Power Standby if ARC was the one that switched it off. */
    static void releaseReachable(Context c) {
        if (!permitted(c) || !Prefs.get(c).getBoolean(LPS_WAS_ON, false)) {
            return;
        }
        try {
            Settings.Global.putInt(c.getContentResolver(), LPS, 1);
            Prefs.get(c).edit().putBoolean(LPS_WAS_ON, false).apply();
        } catch (RuntimeException ignored) {
            // nothing more to do
        }
    }

    static boolean permitted(Context c) {
        return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED;
    }
}
