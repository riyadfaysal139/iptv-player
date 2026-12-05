package com.minipc.iptv;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Named sources (Xtream accounts), switchable, stored as JSON in prefs. */
public final class PlaylistStore {

    public static class Playlist {
        public String name = "";
        public String host = "";
        public String user = "";
        public String pass = "";
        public String type = "xtream";

        public Playlist() {
        }

        public Playlist(String name, String host, String user, String pass) {
            this.name = name;
            this.host = host;
            this.user = user;
            this.pass = pass;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("name", name);
                o.put("host", host);
                o.put("user", user);
                o.put("pass", pass);
                o.put("type", type);
            } catch (Exception ignored) {
            }
            return o;
        }

        public String label() {
            return name == null || name.isEmpty() ? host : name;
        }
    }

    private PlaylistStore() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("iptv", Context.MODE_PRIVATE);
    }

    public static List<Playlist> all(Context c) {
        List<Playlist> out = new ArrayList<>();
        String raw = prefs(c).getString("playlists", "");
        if (raw != null && !raw.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    Playlist p = new Playlist();
                    p.name = o.optString("name", "");
                    p.host = o.optString("host", "");
                    p.user = o.optString("user", "");
                    p.pass = o.optString("pass", "");
                    p.type = o.optString("type", "xtream");
                    out.add(p);
                }
            } catch (Exception ignored) {
            }
        }
        if (out.isEmpty()) {
            Playlist def = new Playlist("Main",
                    prefs(c).getString("host", MainActivity.DEF_HOST),
                    prefs(c).getString("user", MainActivity.DEF_USER),
                    prefs(c).getString("pass", MainActivity.DEF_PASS));
            out.add(def);
            saveAll(c, out);
        }
        return out;
    }

    public static void saveAll(Context c, List<Playlist> list) {
        JSONArray arr = new JSONArray();
        for (Playlist p : list) arr.put(p.toJson());
        prefs(c).edit().putString("playlists", arr.toString()).apply();
    }

    public static int activeIndex(Context c) {
        List<Playlist> list = all(c);
        int i = prefs(c).getInt("playlist_active", 0);
        return i < 0 || i >= list.size() ? 0 : i;
    }

    public static Playlist active(Context c) {
        return all(c).get(activeIndex(c));
    }

    public static void setActive(Context c, int index, boolean clearCache) {
        prefs(c).edit().putInt("playlist_active", Math.max(0, index)).apply();
        if (clearCache) {
            Cache.clear();
            CacheStore.clear(c);
        }
    }

    public static void add(Context c, Playlist p) {
        List<Playlist> list = all(c);
        list.add(p);
        saveAll(c, list);
    }

    public static void removeActive(Context c) {
        List<Playlist> list = all(c);
        if (list.size() <= 1) return;
        int i = activeIndex(c);
        list.remove(i);
        saveAll(c, list);
        prefs(c).edit().putInt("playlist_active", Math.max(0, i - 1)).apply();
        Cache.clear();
        CacheStore.clear(c);
    }
}
