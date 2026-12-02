package io.archud;

import android.content.Context;
import android.os.PowerManager;

/**
 * Turns the TV's screen on, and says so only if the screen really came on. It needs no accessibility service and no
 * adb: ARC LINK is already running on the TV, so it takes a short screen wake lock itself. Some TVs ignore that lock
 * (the screen stays dark), and then the answer is the plain truth so the phone can try the next way.
 */
final class ScreenControl {
    static final String DONE = "Done.";
    static final String DARK = "The TV kept its screen off.";

    private ScreenControl() {
    }

    /** Lights the screen and puts ARC's own keep-reachable locks back; DONE only if the screen is really on. */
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
        if (waitInteractive(pm)) {
            return DONE;
        }
        // the TV ignored the wake lock: use the real WAKEUP key through ARC's own adb, where the user allowed it
        if (AdbClient.authorized(app)) {
            try {
                AdbClient.key(app, 224);
            } catch (java.io.IOException e) {
                // adb is off or refused; the phone may still have the Remote Service route
            }
            if (waitInteractive(pm)) {
                return DONE;
            }
        }
        return DARK;
    }

    private static boolean waitInteractive(PowerManager pm) {
        for (int i = 0; i < 12; i++) {
            if (pm.isInteractive()) {
                return true;
            }
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return pm.isInteractive();
    }
}
