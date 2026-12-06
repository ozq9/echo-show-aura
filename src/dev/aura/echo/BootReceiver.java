package dev.aura.echo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

/** Fire OS launches Amazon's home by name at boot, so bring Aura to the front once it settles. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        final Context app = c.getApplicationContext();
        final PendingResult pr = goAsync();
        Handler h = new Handler(Looper.getMainLooper());
        Runnable launch = () -> app.startActivity(new Intent(app, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        h.post(launch);
        h.postDelayed(launch, 4000);
        h.postDelayed(() -> { launch.run(); pr.finish(); }, 9000);
    }
}
