package rs.ytm.android;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * "Open when you sign in" on Android: after a reboot, open the app only when the
 * user turned that setting on (the {@code boot_start} preference, off by
 * default). The {@code autostart} extra tells Rust this launch came from boot,
 * the same signal the desktop {@code --autostart} flag gives.
 *
 * Not direct-boot aware, so this runs after the user first unlocks the device,
 * when the credential-encrypted preferences can be read. If the user has
 * force-stopped the app, Android will not deliver this broadcast at all until
 * the app is opened by hand once.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        if (!AndroidBridge.prefs(context).getBoolean(AndroidBridge.KEY_BOOT_START, false)) return;
        Intent open = new Intent(context, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        open.putExtra(AndroidBridge.EXTRA_AUTOSTART, true);
        try {
            context.startActivity(open);
        } catch (RuntimeException e) {
            // Some makers' battery managers refuse background starts even from
            // BOOT_COMPLETED; there is nothing else to try from here.
            Log.w("ytm-rs", "boot start refused", e);
        }
    }
}
