package com.minipc.iptv;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/** Offline downloads: fetch a stream to app storage and remember it. */
public final class Downloads {

    public static class Item {
        public String id = "";
        public String kind = "";
        public String name = "";
        public String url = "";
        public String path = "";
        public long bytes;
        public String state = "queued"; // queued | running | done | failed

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("kind", kind);
                o.put("name", name);
                o.put("url", url);
                o.put("path", path);
                o.put("bytes", bytes);
                o.put("state", state);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    private Downloads() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("iptv", Context.MODE_PRIVATE);
    }

    public static List<Item> all(Context c) {
        List<Item> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs(c).getString("downloads", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Item it = new Item();
                it.id = o.optString("id");
                it.kind = o.optString("kind");
                it.name = o.optString("name");
                it.url = o.optString("url");
                it.path = o.optString("path");
                it.bytes = o.optLong("bytes");
                it.state = o.optString("state", "done");
                out.add(it);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public static void save(Context c, List<Item> items) {
        JSONArray a = new JSONArray();
        for (Item it : items) a.put(it.toJson());
        prefs(c).edit().putString("downloads", a.toString()).apply();
    }

    public static void remove(Context c, String id) {
        List<Item> all = all(c);
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i).id.equals(id)) {
                try {
                    new File(all.get(i).path).delete();
                } catch (Exception ignored) {
                }
                all.remove(i);
            }
        }
        save(c, all);
    }

    /** Starts a background download; live streams are capped (a recording, not endless). */
    public static void start(final Context c, final Channel ch, final String url) {
        final List<Item> items = all(c);
        for (Item it : items) {
            if (it.id.equals(ch.id) && "done".equals(it.state)) return; // already have it
        }
        final Item item = new Item();
        item.id = ch.id;
        item.kind = ch.kind;
        item.name = ch.name;
        item.url = url;
        item.state = "running";
        File dir = new File(c.getFilesDir(), "downloads");
        if (!dir.exists()) dir.mkdirs();
        String safe = (ch.name == null ? "item" : ch.name).replaceAll("[^A-Za-z0-9._ -]", "_");
        if (safe.length() > 60) safe = safe.substring(0, 60);
        safe = safe.replace(' ', '_');
        String ext = XtreamClient.KIND_VOD.equals(ch.kind) ? ".mp4"
                : XtreamClient.KIND_LIVE.equals(ch.kind) ? ".ts" : ".mkv";
        item.path = new File(dir, safe + ext).getAbsolutePath();
        items.add(item);
        save(c, items);

        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(20000);
                conn.connect();
                long cap = XtreamClient.KIND_LIVE.equals(ch.kind) ? 24L * 1024 * 1024 : 0;
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(item.path)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    long total = 0;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                        if (cap > 0 && total >= cap) break;
                        if ((total / (2 * 1024 * 1024)) != (item.bytes / (2 * 1024 * 1024))) {
                            item.bytes = total;
                            List<Item> now = all(c);
                            for (Item it : now) if (it.id.equals(item.id)) it.bytes = total;
                            save(c, now);
                        }
                    }
                    item.bytes = total;
                }
                item.state = "done";
            } catch (Exception e) {
                item.state = "failed";
            } finally {
                if (conn != null) conn.disconnect();
            }
            List<Item> now = all(c);
            for (Item it : now) {
                if (it.id.equals(item.id)) {
                    it.bytes = item.bytes;
                    it.state = item.state;
                }
            }
            save(c, now);
        }, "download-" + ch.id).start();
    }
}
