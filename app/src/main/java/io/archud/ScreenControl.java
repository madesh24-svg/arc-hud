package io.archud;

import android.content.Context;
import android.os.PowerManager;

/**
 * Turns the TV's screen on. Needs no accessibility service and no adb: ARC LINK is already running on the TV, so it
 * takes a short screen wake lock itself. This is what the phone's POWER ON ends with, after the network wake.
 */
final class ScreenControl {
    private ScreenControl() {
    }

    /** Lights the screen and puts ARC's own keep-reachable locks back, so the TV stays on the network. */
    @SuppressWarnings("deprecation")
    static String wake(Context c) {
        Context app = c.getApplicationContext();
        PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
        if (pm == null) {
            return "No power service.";
        }
        try {
            PowerManager.WakeLock w = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "archud:wake");
            w.acquire(3000);
        } catch (RuntimeException e) {
            return "Android did not allow waking the screen.";
        }
        // the CPU and Wi-Fi locks of the link service, in case the TV had let them go while it slept
        LinkServer.sync(app);
        return "Done.";
    }
}
