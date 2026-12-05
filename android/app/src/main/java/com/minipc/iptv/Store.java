package com.minipc.iptv;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Favorites and per-tab continue-watching, stored as JSON in SharedPreferences. */
public class Store {

    private static final String PREFS = "iptv";
    private static final String FAVORITES = "favorites_json";

    /** Cached favorite keys ("kind:id") so card binds never parse JSON. */
    private static java.util.Set<String> favKeys = null;

    private Store() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---- serialization (pure, unit-tested) ----

    public static String encode(List<Channel> channels) {
        JSONArray arr = new JSONArray();
        for (Channel c : channels) {
            JSONObject o = new JSONObject();
            try {
                o.put("kind", c.kind);
                o.put("id", c.id);
                o.put("name", c.name);
                o.put("logo", c.logo == null ? "" : c.logo);
                o.put("rating", c.rating == null ? "" : c.rating);
                o.put("ext", c.ext == null ? "" : c.ext);
            } catch (Exception ignored) {
            }
            arr.put(o);
        }
        return arr.toString();
    }

    public static List<Channel> decode(String json) {
        List<Channel> out = new ArrayList<>();
        if (json == null || json.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                out.add(new Channel(o.optString("id"), o.optString("name"),
                        o.optString("logo"), o.optString("rating"), o.optString("ext"),
                        o.optString("kind", XtreamClient.KIND_LIVE)));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    // ---- favorites ----

    public static List<Channel> favorites(Context c, String kind) {
        List<Channel> all = decode(prefs(c).getString(FAVORITES, ""));
        List<Channel> out = new ArrayList<>();
        for (Channel ch : all) if (kind.equals(ch.kind)) out.add(ch);
        return out;
    }

    private static java.util.Set<String> favKeys(Context c) {
        if (favKeys == null) {
            favKeys = new java.util.HashSet<>();
            for (Channel ch : decode(prefs(c).getString(FAVORITES, ""))) {
                favKeys.add(ch.kind + ":" + ch.id);
            }
        }
        return favKeys;
    }

    public static int favoriteCount(Context c, String kind) {
        int n = 0;
        String prefix = kind + ":";
        for (String key : favKeys(c)) {
            if (key.startsWith(prefix)) n++;
        }
        return n;
    }

    public static boolean isFavorite(Context c, String kind, String id) {
        return favKeys(c).contains(kind + ":" + id);
    }

    public static boolean toggleFavorite(Context c, Channel ch) {
        List<Channel> all = decode(prefs(c).getString(FAVORITES, ""));
        for (int i = 0; i < all.size(); i++) {
            Channel f = all.get(i);
            if (f.kind.equals(ch.kind) && f.id.equals(ch.id)) {
                all.remove(i);
                prefs(c).edit().putString(FAVORITES, encode(all)).apply();
                favKeys(c).remove(ch.kind + ":" + ch.id);
                return false;
            }
        }
        all.add(ch);
        prefs(c).edit().putString(FAVORITES, encode(all)).apply();
        favKeys(c).add(ch.kind + ":" + ch.id);
        return true;
    }

    // ---- continue watching (one per tab/kind) ----

    public static void setContinue(Context c, Channel ch) {
        prefs(c).edit().putString("cw_" + ch.kind, encode(java.util.Collections.singletonList(ch)))
                .apply();
    }

    public static Channel continueFor(Context c, String kind) {
        List<Channel> list = continueList(c, kind);
        return list.isEmpty() ? null : list.get(0);
    }

    public static void setSeriesEpisode(Context c, String seriesId, String label, String url) {
        prefs(c).edit()
                .putString("se_" + seriesId + "_label", label)
                .putString("se_" + seriesId + "_url", url)
                .apply();
    }

    public static String[] seriesEpisode(Context c, String seriesId) {
        String label = prefs(c).getString("se_" + seriesId + "_label", null);
        String url = prefs(c).getString("se_" + seriesId + "_url", null);
        if (label == null || url == null) return null;
        return new String[]{label, url};
    }

    public static List<Channel> continueList(Context c, String kind) {
        return decode(prefs(c).getString("cw_" + kind, ""));
    }
}
