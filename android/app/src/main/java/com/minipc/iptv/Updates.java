package com.minipc.iptv;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Update check against a small JSON manifest:
 * { "version": "1.1", "url": "https://…/app-debug.apk", "notes": "what changed" }
 * Android cannot silently replace itself, so this reports and offers the download.
 */
public final class Updates {

    public static class Result {
        public final boolean available;
        public final String version;
        public final String url;
        public final String notes;

        Result(boolean available, String version, String url, String notes) {
            this.available = available;
            this.version = version;
            this.url = url;
            this.notes = notes;
        }
    }

    private Updates() {
    }

    public static String currentVersion(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    public static Result check(Context c, String manifestUrl) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(manifestUrl).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("User-Agent", "IPTVPlayer/" + currentVersion(c));
        StringBuilder sb = new StringBuilder();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
            String line;
            while ((line = in.readLine()) != null) sb.append(line);
        } finally {
            conn.disconnect();
        }
        JSONObject o = new JSONObject(sb.toString());
        String version = o.optString("version", "");
        String url = o.optString("url", "");
        String notes = o.optString("notes", "");
        boolean newer = !version.isEmpty() && !version.equals(currentVersion(c));
        return new Result(newer, version, url, notes);
    }
}
