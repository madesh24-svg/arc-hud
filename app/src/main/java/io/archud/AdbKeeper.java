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

    static boolean permitted(Context c) {
        return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED;
    }
}
