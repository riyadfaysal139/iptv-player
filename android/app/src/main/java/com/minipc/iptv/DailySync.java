package com.minipc.iptv;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

/**
 * Desktop parity: the catalog is refreshed daily. On Android the cache already
 * expires after 24 h, so this job simply drops it on a schedule and lets the
 * next run of the app re-sync.
 */
public final class DailySync extends BroadcastReceiver {

    public static void schedule(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        Intent i = new Intent(c, DailySync.class);
        i.setAction("com.minipc.iptv.DAILY_SYNC");
        PendingIntent pi = PendingIntent.getBroadcast(c, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        long day = 24L * 60 * 60 * 1000;
        am.setInexactRepeating(AlarmManager.RTC, System.currentTimeMillis() + day, day, pi);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        runNow(context);
    }

    /** Drops the catalog cache if the last run is more than a day old. */
    public static boolean runIfDue(Context c) {
        long last = c.getSharedPreferences("iptv", Context.MODE_PRIVATE)
                .getLong("last_daily_sync", 0);
        if (System.currentTimeMillis() - last < 24L * 60 * 60 * 1000) return false;
        runNow(c);
        return true;
    }

    public static void runNow(Context context) {
        Cache.clear();
        CacheStore.clear(context);
        context.getSharedPreferences("iptv", Context.MODE_PRIVATE)
                .edit().putLong("last_daily_sync", System.currentTimeMillis()).apply();
        android.util.Log.i("SYNC", "daily catalog refresh at " + System.currentTimeMillis());
    }
}
