package com.minipc.iptv;

import android.content.Context;
import android.content.SharedPreferences;

/** Dark (default) or light palette, chosen in Settings. */
public final class Theme {

    private Theme() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("iptv", Context.MODE_PRIVATE);
    }

    public static boolean light(Context c) {
        return "light".equals(prefs(c).getString("theme", "dark"));
    }

    public static void setLight(Context c, boolean light) {
        prefs(c).edit().putString("theme", light ? "light" : "dark").apply();
    }

    public static int bg(Context c) {
        return light(c) ? 0xFFF2EEE7 : 0xFF141414;
    }

    public static int ink(Context c) {
        return light(c) ? 0xFF201A15 : 0xFFFFFFFF;
    }

    public static int dim(Context c) {
        return light(c) ? 0xFF5C5148 : 0xFFE5E5E5;
    }

    public static int card(Context c) {
        return light(c) ? 0xFFE4DCD0 : 0xFF1C1C1C;
    }

    public static int accent(Context c) {
        return light(c) ? 0xFF8A3A1E : 0xFFE5C07B;
    }
}
