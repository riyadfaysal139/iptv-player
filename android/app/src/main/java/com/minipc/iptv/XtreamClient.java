package com.minipc.iptv;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Xtream Codes API client: live, VOD and series. */
public class XtreamClient implements Source {

    public static final String KIND_LIVE = "live";
    public static final String KIND_VOD = "vod";
    public static final String KIND_SERIES = "series";

    private final String base;
    private final String user;
    private final String pass;

    public XtreamClient(String base, String user, String pass) {
        String b = base == null ? "" : base.trim();
        if (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        if (!b.startsWith("http")) b = "http://" + b;
        this.base = b;
        this.user = user == null ? "" : user.trim();
        this.pass = pass == null ? "" : pass;
    }

    public String base() {
        return base;
    }

    private String api(String query) throws Exception {
        String url = base + "/player_api.php?username=" + enc(user) + "&password=" + enc(pass)
                + (query == null || query.isEmpty() ? "" : "&" + query);
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "IPTVPlayer/1.0");
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    public List<Category> categories(String kind) throws Exception {
        String action;
        if (KIND_VOD.equals(kind)) action = "get_vod_categories";
        else if (KIND_SERIES.equals(kind)) action = "get_series_categories";
        else action = "get_live_categories";

        JSONArray arr = new JSONArray(api("action=" + action));
        List<Category> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            String parent = o.optString("parent_id", "0");
            out.add(new Category(o.optString("category_id"), o.optString("category_name"),
                    "0".equals(parent) ? null : parent));
        }
        return CategoryTree.organise(out);
    }

    public List<Channel> streams(String kind, String categoryId) throws Exception {
        String action;
        if (KIND_VOD.equals(kind)) action = "get_vod_streams";
        else if (KIND_SERIES.equals(kind)) action = "get_series";
        else action = "get_live_streams";

        String q = "action=" + action
                + (categoryId == null ? "" : "&category_id=" + enc(categoryId));
        JSONArray arr = new JSONArray(api(q));
        List<Channel> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            if (KIND_SERIES.equals(kind)) {
                out.add(new Channel(o.optString("series_id"), o.optString("name"),
                        o.optString("cover"), o.optString("rating"), "", KIND_SERIES));
            } else if (KIND_VOD.equals(kind)) {
                out.add(new Channel(o.optString("stream_id"), o.optString("name"),
                        o.optString("stream_icon"), o.optString("rating"),
                        o.optString("container_extension", "mp4"), KIND_VOD));
            } else {
                out.add(new Channel(o.optString("stream_id"), o.optString("name"),
                        o.optString("stream_icon"), "", "", KIND_LIVE));
            }
        }
        return out;
    }

    public String liveUrl(String streamId) {
        return base + "/live/" + user + "/" + pass + "/" + streamId + ".ts";
    }

    /** Short EPG for a live stream (titles/descriptions are base64). */
    public org.json.JSONArray shortEpg(String streamId) throws Exception {
        org.json.JSONObject o = new JSONObject(api(
                "action=get_short_epg&stream_id=" + enc(streamId) + "&limit=8"));
        return o.optJSONArray("epg_listings");
    }

    public String episodeUrl(String episodeId, String ext) {
        String e = (ext == null || ext.isEmpty()) ? "mkv" : ext;
        return base + "/series/" + user + "/" + pass + "/" + episodeId + "." + e;
    }

    public String movieUrl(String streamId, String ext) {
        String e = (ext == null || ext.isEmpty()) ? "mp4" : ext;
        return base + "/movie/" + user + "/" + pass + "/" + streamId + "." + e;
    }

    public org.json.JSONObject seriesInfo(String seriesId) throws Exception {
        return new JSONObject(api("action=get_series_info&series_id=" + enc(seriesId)));
    }

    /** Resolves the first episode of a series to a playable URL. */
    public String firstEpisodeUrl(String seriesId) throws Exception {
        JSONObject o = new JSONObject(api("action=get_series_info&series_id=" + enc(seriesId)));
        JSONObject episodes = o.optJSONObject("episodes");
        if (episodes == null) return null;
        JSONArray seasons = episodes.names();
        if (seasons == null || seasons.length() == 0) return null;
        JSONArray list = episodes.optJSONArray(seasons.getString(0));
        if (list == null || list.length() == 0) return null;
        JSONObject ep = list.getJSONObject(0);
        String eid = ep.optString("id");
        String ext = ep.optString("container_extension", "mkv");
        return base + "/series/" + user + "/" + pass + "/" + eid + "." + ext;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }
}
